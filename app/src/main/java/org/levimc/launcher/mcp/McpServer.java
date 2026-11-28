package org.levimc.launcher.mcp;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Streamable-HTTP JSON-RPC 2.0 endpoint of the LeviLauncher MCP server.
 *
 * <p>This class owns the protocol: JSON-RPC framing, {@code initialize},
 * {@code notifications/initialized}, {@code ping}, {@code tools/list} and {@code tools/call},
 * MCP session ids and the auth handshake. The transport (Ktor CIO) lives in
 * {@link McpHttpHost} and only converts HTTP requests into {@link HttpRequest} values, so the
 * protocol layer stays plain Java and has no coroutine plumbing.</p>
 *
 * <p>Accepted protocol revisions: {@value #PROTOCOL_2025_06_18} and
 * {@value #PROTOCOL_2025_03_26}. Responses are {@code application/json}; when the client asks
 * for {@code text/event-stream} the single JSON response is framed as one SSE message.</p>
 */
public final class McpServer {
    private static final String TAG = "McpServer";

    /** Path of the JSON-RPC endpoint. */
    public static final String PATH_MCP = "/mcp";
    /** Health probe path. */
    public static final String PATH_HEALTH = "/health";
    /** Newest protocol revision this server implements. */
    public static final String PROTOCOL_2025_06_18 = "2025-06-18";
    /** Previous protocol revision, still accepted for older clients. */
    public static final String PROTOCOL_2025_03_26 = "2025-03-26";
    public static final List<String> SUPPORTED_PROTOCOLS =
            Collections.unmodifiableList(java.util.Arrays.asList(PROTOCOL_2025_06_18, PROTOCOL_2025_03_26));

    private static final int MAX_SESSIONS = 16;
    private static final long SESSION_IDLE_MILLIS = 30L * 60L * 1000L;
    private static final int MAX_SEEN_REQUESTS = 2048;
    private static final int MAX_BODY_BYTES = 1 << 20;

    private final McpServerManager manager;
    private final McpAuth auth;
    private final ConcurrentHashMap<String, Session> sessions = new ConcurrentHashMap<>();
    private final String serverVersion;

    /** One HTTP request, already decoded by the transport. */
    public static final class HttpRequest {
        public final String method;
        public final String path;
        public final Map<String, String> headers;
        public final String body;
        public final String remoteAddress;

        public HttpRequest(String method, String path, Map<String, String> headers, String body,
                           String remoteAddress) {
            this.method = method == null ? "GET" : method.toUpperCase(Locale.US);
            this.path = path == null ? "/" : path;
            this.headers = headers == null ? Collections.<String, String>emptyMap() : new LinkedHashMap<>(headers);
            this.body = body == null ? "" : body;
            this.remoteAddress = remoteAddress == null ? "" : remoteAddress;
        }

        /** Header lookup that ignores case, matching HTTP semantics. */
        public String header(String name) {
            String direct = headers.get(name);
            if (direct != null) return direct;
            String lower = name.toLowerCase(Locale.US);
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().toLowerCase(Locale.US).equals(lower)) {
                    return entry.getValue();
                }
            }
            return null;
        }
    }

    /** One HTTP response handed back to the transport. */
    public static final class HttpResponse {
        public final int status;
        public final String contentType;
        public final String body;
        public final Map<String, String> headers;

        public HttpResponse(int status, String contentType, String body, Map<String, String> headers) {
            this.status = status;
            this.contentType = contentType;
            this.body = body == null ? "" : body;
            this.headers = headers == null ? new LinkedHashMap<String, String>() : headers;
        }

        public static HttpResponse text(int status, String contentType, String body) {
            return new HttpResponse(status, contentType, body, new LinkedHashMap<String, String>());
        }

        public static HttpResponse json(int status, JSONObject body) {
            return text(status, "application/json", body.toString());
        }

        public HttpResponse withHeader(String name, String value) {
            headers.put(name, value);
            return this;
        }
    }

    McpServer(McpServerManager manager) {
        this.manager = manager;
        this.auth = new McpAuth(manager);
        this.serverVersion = readVersion();
    }

    private static String readVersion() {
        try {
            return org.levimc.launcher.BuildConfig.VERSION_NAME;
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    // ------------------------------------------------------------- transport

    /** Routes one request; never throws. */
    public HttpResponse handle(HttpRequest request) {
        try {
            String path = normalizePath(request.path);
            if (PATH_MCP.equals(path)) {
                if ("POST".equals(request.method)) return handlePost(request);
                if ("GET".equals(request.method)) {
                    boolean wantsHtml = contains(request.header("accept"), "text/html");
                    return wantsHtml ? landingPage() : errorResponse(405, "method not allowed");
                }
                if ("DELETE".equals(request.method)) return new HttpResponse(204, "text/plain", "", null);
                return errorResponse(405, "method not allowed");
            }
            if (PATH_HEALTH.equals(path)) {
                return health(request);
            }
            if ("/".equals(path) || "/index.html".equals(path)) {
                if (!auth.remoteAllowed(request.remoteAddress)) return errorResponse(403, "forbidden");
                return landingPage();
            }
            return errorResponse(404, "not found");
        } catch (RuntimeException error) {
            Log.w(TAG, "MCP request failed", error);
            return errorResponse(500, "internal error");
        }
    }

    private static String normalizePath(String path) {
        int query = path.indexOf('?');
        String result = query >= 0 ? path.substring(0, query) : path;
        if (result.isEmpty()) return "/";
        if (result.length() > 1 && result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    private HttpResponse health(HttpRequest request) {
        if (!auth.remoteAllowed(request.remoteAddress)) return errorResponse(403, "forbidden");
        JSONObject json = new JSONObject();
        try {
            json.put("ok", true);
            json.put("running", manager.isRunning());
            json.put("version", serverVersion);
            json.put("tools", manager.registry().toolNames().size());
            json.put("sessions", sessions.size());
        } catch (Exception ignored) {
        }
        return HttpResponse.json(200, json);
    }

    private HttpResponse landingPage() {
        String endpoint = escapeHtml(manager.getLoopbackEndpointUrl());
        String body = "<!doctype html><html lang=\"en\"><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>LeviLauncher MCP</title>"
                + "<style>:root{color-scheme:light dark;font:16px/1.6 system-ui,sans-serif}"
                + "body{max-width:38rem;margin:12vh auto;padding:24px}"
                + "main{padding:32px;border:1px solid #8886;border-radius:24px}"
                + "code{display:block;padding:16px;border-radius:12px;background:#8882;overflow-wrap:anywhere}"
                + "p{margin-block:20px}</style>"
                + "<main><h1>LeviLauncher MCP</h1>"
                + "<p>The launcher exposes an authenticated Model Context Protocol endpoint.</p>"
                + "<code>POST " + endpoint + "</code>"
                + "<p>Send <code>Authorization: Bearer &lt;token&gt;</code> with every request. "
                + "Copy the full connection settings from LeviLauncher &gt; Settings &gt; MCP.</p>"
                + "</main></html>";
        return HttpResponse.text(200, "text/html; charset=utf-8", body)
                .withHeader("Cache-Control", "no-store")
                .withHeader("X-Content-Type-Options", "nosniff");
    }

    private static String escapeHtml(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static HttpResponse errorResponse(int status, String message) {
        JSONObject json = new JSONObject();
        try {
            json.put("ok", false);
            json.put("error", message);
        } catch (Exception ignored) {
        }
        return HttpResponse.json(status, json);
    }

    // ------------------------------------------------------------- JSON-RPC

    private HttpResponse handlePost(HttpRequest request) {
        McpAuth.Decision decision = auth.check(request.remoteAddress, request.header("authorization"));
        if (decision == McpAuth.Decision.REMOTE_FORBIDDEN) return errorResponse(403, "forbidden");
        if (decision == McpAuth.Decision.UNAUTHORIZED) {
            return errorResponse(401, "unauthorized").withHeader("WWW-Authenticate", "Bearer");
        }
        String contentType = request.header("content-type");
        if (contentType != null && !contains(contentType.toLowerCase(Locale.US), "application/json")) {
            return errorResponse(415, "content-type must be application/json");
        }
        if (request.body.getBytes().length > MAX_BODY_BYTES) return errorResponse(413, "payload too large");

        long started = System.currentTimeMillis();
        JSONObject rpc;
        try {
            rpc = new JSONObject(request.body);
        } catch (Exception error) {
            return respond(request, jsonRpcError(null, -32700, "parse error"), started, "parse", "error");
        }
        Object id = optId(rpc);
        String method = rpc.optString("method", "");
        String jsonrpc = rpc.optString("jsonrpc", "");
        boolean validId = id == null || id instanceof String || id instanceof Number;
        if (!"2.0".equals(jsonrpc) || method.isEmpty() || !validId) {
            return respond(request, jsonRpcError(id, -32600, "invalid request"), started, "invalid", "error");
        }
        String operation = "tools/call".equals(method) ? toolName(rpc) : method;
        try {
            if ("initialize".equals(method)) {
                return respond(request, initialize(rpc, request, id), started, operation, "ok");
            }
            if (id == null) {
                if ("notifications/initialized".equals(method)) {
                    Session notified = sessionFor(request.header("mcp-session-id"));
                    if (notified != null) notified.initialized = true;
                }
                return respond(request, null, started, operation, "accepted");
            }
            Session session = sessionFor(request.header("mcp-session-id"));
            if (session == null) {
                return respond(request, jsonRpcError(id, -32600, "unknown or expired session"),
                        started, operation, "error");
            }
            session.touch();
            if (!session.initialized) {
                return respond(request, jsonRpcError(id, -32600, "session not initialized"),
                        started, operation, "error");
            }
            if (!session.markSeen(id.toString())) {
                return respond(request, jsonRpcError(id, -32600, "duplicate request id"),
                        started, operation, "error");
            }
            JSONObject result = dispatch(session, method, rpc.optJSONObject("params"), id);
            if (result == null) {
                return respond(request, jsonRpcError(id, -32601, "method not found"), started, operation, "error");
            }
            return respond(request, result, started, operation, "ok");
        } catch (RuntimeException error) {
            Log.w(TAG, "MCP dispatch failed for " + method, error);
            return respond(request, jsonRpcError(id, -32603, "internal error"), started, operation, "error");
        }
    }

    private JSONObject dispatch(Session session, String method, JSONObject params, Object id) {
        if ("ping".equals(method)) {
            return jsonRpcResult(id, new JSONObject());
        }
        if ("tools/list".equals(method)) return jsonRpcResult(id, toolsList());
        if ("tools/call".equals(method)) return jsonRpcResult(id, toolsCall(params));
        return null;
    }

    private JSONObject initialize(JSONObject rpc, HttpRequest request, Object id) {
        JSONObject params = rpc.optJSONObject("params");
        String requested = params == null ? "" : params.optString("protocolVersion", "");
        String protocol = SUPPORTED_PROTOCOLS.contains(requested) ? requested : PROTOCOL_2025_06_18;
        String clientName = "MCP client";
        if (params != null) {
            JSONObject clientInfo = params.optJSONObject("clientInfo");
            if (clientInfo != null) {
                String name = clientInfo.optString("name", "").trim();
                if (!name.isEmpty()) clientName = name.length() > 100 ? name.substring(0, 100) : name;
            }
        }
        Session session = createSession(protocol, clientName);
        JSONObject result = new JSONObject();
        JSONObject capabilities = new JSONObject();
        JSONObject tools = new JSONObject();
        JSONObject serverInfo = new JSONObject();
        try {
            tools.put("listChanged", false);
            capabilities.put("tools", tools);
            serverInfo.put("name", "levilauncher");
            serverInfo.put("version", serverVersion);
            result.put("protocolVersion", protocol);
            result.put("capabilities", capabilities);
            result.put("serverInfo", serverInfo);
            result.put("instructions", "LeviLauncher MCP: inspect and control the launcher, its "
                    + "instances, files, logs, mods and the running Minecraft game. Every tool returns "
                    + "a JSON object with \"ok\": true, or {\"ok\": false, \"error\": \"...\"}.");
        } catch (Exception ignored) {
        }
        JSONObject response = jsonRpcResult(id, result);
        if (session != null) {
            try {
                response.put("_session", session.id);
            } catch (Exception ignored) {
            }
        }
        return response;
    }

    private JSONObject toolsList() {
        JSONObject result = new JSONObject();
        JSONArray array = new JSONArray();
        try {
            for (McpTool tool : manager.registry().tools()) {
                JSONObject entry = new JSONObject();
                entry.put("name", tool.name());
                entry.put("description", tool.description());
                entry.put("inputSchema", tool.inputSchema());
                JSONObject annotations = new JSONObject();
                annotations.put("readOnlyHint", tool.readOnly());
                annotations.put("openWorldHint", false);
                entry.put("annotations", annotations);
                array.put(entry);
            }
            result.put("tools", array);
        } catch (Exception error) {
            Log.w(TAG, "tools/list failed", error);
        }
        return result;
    }

    private JSONObject toolsCall(JSONObject params) {
        if (params == null) return toolError("INVALID_PARAMS: params are required");
        String name = params.optString("name", "");
        if (name.isEmpty()) return toolError("INVALID_PARAMS: tool name is required");
        JSONObject arguments = params.optJSONObject("arguments");
        JSONObject output = manager.registry().call(name, arguments == null ? new JSONObject() : arguments);
        JSONObject result = new JSONObject();
        try {
            JSONArray content = new JSONArray();
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", output.toString());
            content.put(text);
            result.put("content", content);
            result.put("isError", !output.optBoolean("ok", false));
        } catch (Exception ignored) {
        }
        return result;
    }

    private static JSONObject toolError(String message) {
        JSONObject result = new JSONObject();
        try {
            JSONArray content = new JSONArray();
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", new JSONObject().put("ok", false).put("error", message).toString());
            content.put(text);
            result.put("content", content);
            result.put("isError", true);
        } catch (Exception ignored) {
        }
        return result;
    }

    private static String toolName(JSONObject rpc) {
        JSONObject params = rpc.optJSONObject("params");
        return params == null ? "tools/call" : params.optString("name", "tools/call");
    }

    private HttpResponse respond(HttpRequest request, JSONObject payload, long started,
                                 String operation, String status) {
        long duration = System.currentTimeMillis() - started;
        String sessionId = null;
        if (payload != null && payload.opt("_session") instanceof String) {
            sessionId = (String) payload.remove("_session");
        }
        String accept = request.header("accept");
        boolean sse = contains(accept, "text/event-stream") && !contains(accept, "application/json");
        HttpResponse response;
        if (payload == null) {
            response = HttpResponse.text(202, "text/plain; charset=utf-8", "");
        } else if (sse) {
            String framed = "event: message\ndata: " + payload.toString() + "\n\n";
            response = HttpResponse.text(200, "text/event-stream", framed)
                    .withHeader("Cache-Control", "no-store");
        } else {
            response = HttpResponse.json(200, payload);
        }
        if (sessionId != null) response.withHeader("Mcp-Session-Id", sessionId);
        manager.getRequestLog().record(operation, status, request.remoteAddress, duration);
        return response;
    }

    private static JSONObject jsonRpcResult(Object id, JSONObject result) {
        JSONObject json = new JSONObject();
        try {
            json.put("jsonrpc", "2.0");
            json.put("id", id == null ? JSONObject.NULL : id);
            json.put("result", result);
        } catch (Exception ignored) {
        }
        return json;
    }

    private static JSONObject jsonRpcError(Object id, int code, String message) {
        JSONObject json = new JSONObject();
        JSONObject error = new JSONObject();
        try {
            error.put("code", code);
            error.put("message", message);
            json.put("jsonrpc", "2.0");
            json.put("id", id == null ? JSONObject.NULL : id);
            json.put("error", error);
        } catch (Exception ignored) {
        }
        return json;
    }

    private static Object optId(JSONObject rpc) {
        Object value = rpc.opt("id");
        if (value == null || value == JSONObject.NULL) return null;
        return value;
    }

    // --------------------------------------------------------------- session

    private static final class Session {
        final String id;
        final String protocolVersion;
        final String clientName;
        final long createdAt = System.currentTimeMillis();
        volatile long lastActivity = System.currentTimeMillis();
        volatile boolean initialized;
        private final CopyOnWriteArraySet<String> seen = new CopyOnWriteArraySet<>();

        Session(String id, String protocolVersion, String clientName) {
            this.id = id;
            this.protocolVersion = protocolVersion;
            this.clientName = clientName;
        }

        void touch() {
            lastActivity = System.currentTimeMillis();
        }

        boolean markSeen(String requestId) {
            if (seen.size() >= MAX_SEEN_REQUESTS) return false;
            return seen.add(requestId);
        }

        boolean expired() {
            return System.currentTimeMillis() - lastActivity > SESSION_IDLE_MILLIS;
        }
    }

    private Session createSession(String protocol, String clientName) {
        try {
            expireSessions();
            if (sessions.size() >= MAX_SESSIONS) return null;
            Session session = new Session(UUID.randomUUID().toString(), protocol, clientName);
            sessions.put(session.id, session);
            session.initialized = true;
            return session;
        } catch (RuntimeException error) {
            Log.w(TAG, "cannot create MCP session", error);
            return null;
        }
    }

    private Session sessionFor(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return null;
        Session session = sessions.get(sessionId);
        if (session == null) return null;
        if (session.expired()) {
            sessions.remove(sessionId);
            return null;
        }
        return session;
    }

    private void expireSessions() {
        for (Session session : new ArrayList<>(sessions.values())) {
            if (session.expired()) sessions.remove(session.id);
        }
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.US).contains(needle);
    }
}
