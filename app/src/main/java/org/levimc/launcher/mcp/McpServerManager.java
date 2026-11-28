package org.levimc.launcher.mcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process-wide owner of the LeviLauncher MCP endpoint.
 *
 * <p>The manager keeps the small set of preferences the MCP layer needs (enabled flag, port,
 * LAN flag and the bearer token) in its own SharedPreferences file so {@code FeatureSettings}
 * stays untouched. All listener work happens on a single background thread: {@link #start()}
 * and {@link #stop()} only enqueue work, so callers on the UI thread never block.</p>
 *
 * <p>The server is off by default, binds {@code 127.0.0.1} unless the LAN switch is on, and a
 * busy port is reported through {@link #getLastError()} instead of crashing the process.</p>
 */
public final class McpServerManager {
    private static final String TAG = "McpServerManager";
    private static final String PREFS_NAME = "mcp_server";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_PORT = "port";
    private static final String KEY_LAN = "lan";
    private static final String KEY_TOKEN = "token";

    /** Default loopback port of the MCP endpoint. */
    public static final int DEFAULT_PORT = 8780;
    private static final int MIN_PORT = 1024;
    private static final int MAX_PORT = 65535;

    private static volatile McpServerManager instance;
    private static final Object INSTALL_LOCK = new Object();

    private final Context appContext;
    private final SharedPreferences prefs;
    private final ExecutorService worker;
    private final AtomicBoolean startStopInFlight = new AtomicBoolean(false);
    private final McpRequestLog requestLog = new McpRequestLog();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile McpToolRegistry registry;
    private volatile McpServer server;
    private volatile McpHttpHost host;
    private volatile boolean running;
    private volatile String lastError;
    private volatile long startedAtMillis;
    private volatile int port;
    private volatile boolean lanEnabled;
    private volatile boolean enabled;

    /** UI refresh hook: fired on the worker thread after every status change. */
    public interface Listener {
        void onMcpStateChanged();
    }

    private McpServerManager(Context context) {
        this.appContext = context.getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        // The settings tools read FeatureSettings reflectively; make sure it has an app context
        // even when the MCP layer is touched before LauncherApplication.onCreate finished.
        try {
            org.levimc.launcher.settings.FeatureSettings.init(appContext);
        } catch (Throwable ignored) {
        }
        this.worker = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread thread = new Thread(r, "mcp-server");
                thread.setDaemon(true);
                return thread;
            }
        });
        this.port = clampPort(prefs.getInt(KEY_PORT, DEFAULT_PORT));
        this.lanEnabled = prefs.getBoolean(KEY_LAN, false);
        this.enabled = prefs.getBoolean(KEY_ENABLED, false);
        ensureToken();
    }

    /**
     * Returns the manager, installing it on first use. Safe to call from any thread and any
     * {@link Context} (activity or application).
     */
    public static McpServerManager get(Context context) {
        McpServerManager result = instance;
        if (result != null) return result;
        install(context);
        return instance;
    }

    /**
     * Creates the singleton and wires the process-wide hooks it needs. Idempotent, so
     * {@code Application.onCreate()} may call it unconditionally. Does not start the server
     * unless the user already enabled it.
     */
    public static void install(Context context) {
        if (context == null) return;
        synchronized (INSTALL_LOCK) {
            if (instance != null) return;
            McpServerManager manager = new McpServerManager(context);
            instance = manager;
            ActivityTracker.install(manager.appContext);
            if (manager.enabled) {
                manager.start();
            }
        }
    }

    // ------------------------------------------------------------------ state

    /** Whether the user enabled the endpoint. Turning it on starts the server. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Enables or disables the endpoint, persisting the choice and (de)starting the server. */
    public void setEnabled(boolean value) {
        boolean changed = enabled != value;
        enabled = value;
        prefs.edit().putBoolean(KEY_ENABLED, value).apply();
        if (changed) notifyListeners();
        if (value) {
            start();
        } else {
            stop();
        }
    }

    /** True once the listener is bound and accepting requests. */
    public boolean isRunning() {
        return running;
    }

    /** Human readable reason for the last failed start, or {@code null}. */
    @Nullable
    public String getLastError() {
        return lastError;
    }

    // ------------------------------------------------------------- lifecycle

    /** Starts the server on the background thread; a failure is reported via {@link #getLastError()}. */
    public void start() {
        enqueue(new Runnable() {
            @Override
            public void run() {
                startNow();
            }
        });
    }

    /** Stops the server on the background thread. */
    public void stop() {
        enqueue(new Runnable() {
            @Override
            public void run() {
                stopNow();
            }
        });
    }

    /** Stops and starts again, picking up a changed port or LAN flag. */
    public void restart() {
        enqueue(new Runnable() {
            @Override
            public void run() {
                stopNow();
                startNow();
            }
        });
    }

    private void enqueue(Runnable task) {
        try {
            worker.execute(task);
        } catch (RuntimeException error) {
            Log.w(TAG, "MCP worker rejected a task", error);
        }
    }

    private void startNow() {
        if (running) return;
        if (!startStopInFlight.compareAndSet(false, true)) return;
        try {
            String bindHost = lanEnabled ? "0.0.0.0" : "127.0.0.1";
            McpServer protocol = new McpServer(this);
            McpHttpHost newHost = new McpHttpHost(protocol, bindHost, port);
            newHost.start();
            server = protocol;
            host = newHost;
            running = true;
            lastError = null;
            startedAtMillis = System.currentTimeMillis();
            prefs.edit().putString("last_error", null).apply();
        } catch (Throwable error) {
            host = null;
            server = null;
            running = false;
            lastError = describe(error);
            Log.w(TAG, "MCP server did not start", error);
        } finally {
            startStopInFlight.set(false);
            notifyListeners();
        }
    }

    private void stopNow() {
        McpHttpHost current = host;
        host = null;
        server = null;
        running = false;
        if (current != null) {
            try {
                current.stop();
            } catch (Throwable error) {
                Log.w(TAG, "MCP server did not stop cleanly", error);
            }
        }
        notifyListeners();
    }

    private static String describe(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        String message = cause.getMessage();
        if (cause instanceof java.net.BindException || (message != null && message.contains("EADDRINUSE"))) {
            return "port in use";
        }
        if (message == null || message.isEmpty()) return cause.getClass().getSimpleName();
        return message;
    }

    // ---------------------------------------------------------------- config

    /** Endpoint URL for MCP clients; loopback unless the LAN switch is on. */
    public String getEndpointUrl() {
        String baseHost = lanEnabled ? lanAddressOrLoopback() : "127.0.0.1";
        return "http://" + baseHost + ":" + port + McpServer.PATH_MCP;
    }

    /** Loopback URL regardless of the LAN flag. */
    public String getLoopbackEndpointUrl() {
        return "http://127.0.0.1:" + port + McpServer.PATH_MCP;
    }

    /** Bearer token expected in the {@code Authorization} header. */
    public String getBearerToken() {
        return ensureToken();
    }

    /** Replaces the bearer token; running clients must be reconfigured. */
    public void rotateBearerToken() {
        String token = newToken();
        prefs.edit().putString(KEY_TOKEN, token).apply();
        notifyListeners();
    }

    /** TCP port of the endpoint. */
    public int getPort() {
        return port;
    }

    /** Sets the port; restarts the listener when it is already running. */
    public void setPort(int value) {
        int clamped = clampPort(value);
        if (clamped == port) return;
        port = clamped;
        prefs.edit().putInt(KEY_PORT, clamped).apply();
        notifyListeners();
        if (running) restart();
    }

    /** Whether the listener is reachable from other devices on the network. */
    public boolean isLanEnabled() {
        return lanEnabled;
    }

    /** Enables binding to all interfaces; restarts the listener when it is running. */
    public void setLanEnabled(boolean value) {
        if (lanEnabled == value) return;
        lanEnabled = value;
        prefs.edit().putBoolean(KEY_LAN, value).apply();
        notifyListeners();
        if (running) restart();
    }

    /** Names of every tool the endpoint advertises, in registry order. */
    public List<String> listToolNames() {
        return registry().toolNames();
    }

    /** Wall-clock time the current run started, or 0 when stopped. */
    public long getStartedAtMillis() {
        return running ? startedAtMillis : 0L;
    }

    // ------------------------------------------------------- internal access

    /** Application context the manager was installed with; tools use it for storage and bridges. */
    public Context context() {
        return appContext;
    }

    McpServer server() {
        return server;
    }

    /** Recent request log shared with the settings screen. */
    public McpRequestLog getRequestLog() {
        return requestLog;
    }

    /** Tool registry (created once, thread safe). */
    public McpToolRegistry registry() {
        McpToolRegistry result = registry;
        if (result != null) return result;
        synchronized (this) {
            if (registry == null) registry = new McpToolRegistry(this);
            return registry;
        }
    }

    /** Snapshot of the status block the settings screen renders. */
    public JSONObject statusJson() {
        JSONObject json = new JSONObject();
        try {
            json.put("enabled", enabled);
            json.put("running", running);
            json.put("endpoint", getEndpointUrl());
            json.put("port", port);
            json.put("lan", lanEnabled);
            json.put("tool_count", listToolNames().size());
            json.put("started_at", running ? startedAtMillis : 0L);
            if (lastError != null) json.put("last_error", lastError);
        } catch (Exception ignored) {
        }
        return json;
    }

    // -------------------------------------------------------------- listener

    /** Registers a listener; the settings screen uses it to refresh live. */
    public void addStatusListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    /** Removes a previously registered listener. */
    public void removeStatusListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            try {
                listener.onMcpStateChanged();
            } catch (RuntimeException error) {
                Log.w(TAG, "MCP listener failed", error);
            }
        }
    }

    // ----------------------------------------------------------------- token

    private String ensureToken() {
        String stored = prefs.getString(KEY_TOKEN, null);
        if (stored != null && stored.length() >= 32) return stored;
        String token = newToken();
        prefs.edit().putString(KEY_TOKEN, token).apply();
        return token;
    }

    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return android.util.Base64.encodeToString(bytes,
                android.util.Base64.NO_WRAP | android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING);
    }

    // ---------------------------------------------------------------- helpers

    private static int clampPort(int value) {
        if (value < MIN_PORT || value > MAX_PORT) return DEFAULT_PORT;
        return value;
    }

    private static String lanAddressOrLoopback() {
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            List<String> candidates = new ArrayList<>();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface networkInterface = interfaces.nextElement();
                if (!networkInterface.isUp() || networkInterface.isLoopback()) continue;
                Enumeration<InetAddress> addresses = networkInterface.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        candidates.add(address.getHostAddress());
                    }
                }
            }
            Collections.sort(candidates);
            if (!candidates.isEmpty()) return candidates.get(0);
        } catch (Exception ignored) {
        }
        return "127.0.0.1";
    }

    /** Build/version block used by {@code app_status}. */
    public static JSONObject deviceSummary() {
        JSONObject json = new JSONObject();
        try {
            json.put("sdk", Build.VERSION.SDK_INT);
            json.put("release", Build.VERSION.RELEASE);
            json.put("model", Build.MODEL);
            json.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown");
        } catch (Exception ignored) {
        }
        return json;
    }
}
