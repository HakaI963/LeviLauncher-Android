package org.levimc.launcher.mcp;

import android.content.Context;

import org.json.JSONObject;

/**
 * Base class for the MCP tools: holds the advertised metadata and the argument helpers every
 * tool needs, so each implementation stays a few lines long.
 */
public abstract class AbstractMcpTool implements McpTool {
    protected final McpServerManager manager;
    protected final Context context;
    private final String name;
    private final String description;
    private final JSONObject schema;
    private final boolean readOnly;

    /** Convenience for the (frequent) read-write tool case. */
    protected AbstractMcpTool(McpServerManager manager, String name, String description,
                              JSONObject schema) {
        this(manager, name, description, schema, false);
    }

    protected AbstractMcpTool(McpServerManager manager, String name, String description,
                              JSONObject schema, boolean readOnly) {
        this.manager = manager;
        this.context = manager.context();
        this.name = name;
        this.description = description;
        this.schema = schema == null ? McpJson.schema() : schema;
        this.readOnly = readOnly;
    }

    @Override
    public final String name() {
        return name;
    }

    @Override
    public final String description() {
        return description;
    }

    @Override
    public final JSONObject inputSchema() {
        return schema;
    }

    @Override
    public final boolean readOnly() {
        return readOnly;
    }

    // ------------------------------------------------------------ arguments

    /** Required string argument; empty values are rejected. */
    protected static String requireString(JSONObject arguments, String key) {
        if (arguments == null) throw new IllegalArgumentException(key + " is required");
        String value = arguments.optString(key, "");
        if (value.trim().isEmpty()) throw new IllegalArgumentException(key + " is required");
        return value;
    }

    /** Optional string argument with a fallback. */
    protected static String stringArg(JSONObject arguments, String key, String fallback) {
        if (arguments == null) return fallback;
        String value = arguments.optString(key, "");
        return value == null || value.isEmpty() ? fallback : value;
    }

    /** Optional string argument, returning {@code null} when absent. */
    protected static String optionalString(JSONObject arguments, String key) {
        if (arguments == null) return null;
        if (!arguments.has(key) || arguments.isNull(key)) return null;
        String value = arguments.optString(key, "");
        return value.isEmpty() ? null : value;
    }

    /** Integer argument with a fallback. */
    protected static int intArg(JSONObject arguments, String key, int fallback) {
        if (arguments == null) return fallback;
        return arguments.optInt(key, fallback);
    }

    /** Integer argument clamped into {@code [min, max]}. */
    protected static int clampedInt(JSONObject arguments, String key, int fallback, int min, int max) {
        int value = intArg(arguments, key, fallback);
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    /** Boolean argument with a fallback. */
    protected static boolean boolArg(JSONObject arguments, String key, boolean fallback) {
        if (arguments == null) return fallback;
        return arguments.optBoolean(key, fallback);
    }

    /** Wraps an unexpected failure into the standard error result. */
    protected static JSONObject failed(String prefix, Throwable error) {
        String message = error == null ? null : error.getMessage();
        if (message == null || message.isEmpty()) {
            message = error == null ? "unknown error" : error.getClass().getSimpleName();
        }
        return McpJson.error(prefix == null || prefix.isEmpty() ? message : prefix + ": " + message);
    }
}
