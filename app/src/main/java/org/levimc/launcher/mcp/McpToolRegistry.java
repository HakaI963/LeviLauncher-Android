package org.levimc.launcher.mcp;

import android.util.Log;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Name to {@link McpTool} map backing {@code tools/list} and {@code tools/call}.
 *
 * <p>Every domain lives in its own class under {@code org.levimc.launcher.mcp.tools}; this
 * registry only orders them and normalizes the result contract: a tool always produces a JSON
 * object, and a thrown exception becomes {@code {"ok":false,"error":"..."}} so a bad argument
 * can never tear down the HTTP call.</p>
 */
public final class McpToolRegistry {
    private static final String TAG = "McpToolRegistry";

    private final Map<String, McpTool> byName = new LinkedHashMap<>();
    private final List<McpTool> ordered;

    public McpToolRegistry(McpServerManager manager) {
        org.levimc.launcher.mcp.tools.AppTools.register(this, manager);
        org.levimc.launcher.mcp.tools.InstanceTools.register(this, manager);
        org.levimc.launcher.mcp.tools.FileTools.register(this, manager);
        org.levimc.launcher.mcp.tools.LogTools.register(this, manager);
        org.levimc.launcher.mcp.tools.ModTools.register(this, manager);
        org.levimc.launcher.mcp.tools.WorldTools.register(this, manager);
        org.levimc.launcher.mcp.tools.SettingsTools.register(this, manager);
        org.levimc.launcher.mcp.tools.UiTools.register(this, manager);
        org.levimc.launcher.mcp.tools.GameTools.register(this, manager);
        org.levimc.launcher.mcp.tools.DevTools.register(this, manager);
        org.levimc.launcher.mcp.tools.VDisplayTools.register(this, manager);
        this.ordered = Collections.unmodifiableList(new ArrayList<>(byName.values()));
    }

    /** Adds a tool; duplicate names keep the first registration. */
    public void add(McpTool tool) {
        if (tool == null || tool.name() == null || tool.name().isEmpty()) return;
        if (byName.containsKey(tool.name())) {
            Log.w(TAG, "duplicate MCP tool ignored: " + tool.name());
            return;
        }
        byName.put(tool.name(), tool);
    }

    /** All tools, in registration order. */
    public List<McpTool> tools() {
        return ordered;
    }

    /** All tool names, in registration order. */
    public List<String> toolNames() {
        List<String> names = new ArrayList<>(ordered.size());
        for (McpTool tool : ordered) names.add(tool.name());
        return Collections.unmodifiableList(names);
    }

    /** Whether a tool with this name exists. */
    public boolean has(String name) {
        return name != null && byName.containsKey(name);
    }

    /** Runs one tool and always returns a JSON object. */
    public JSONObject call(String name, JSONObject arguments) {
        McpTool tool = name == null ? null : byName.get(name);
        if (tool == null) return McpJson.error("unknown tool: " + name);
        JSONObject argumentsOrDefault = arguments == null ? new JSONObject() : arguments;
        try {
            JSONObject result = tool.call(argumentsOrDefault);
            if (result == null) return McpJson.error(tool.name() + " returned no result");
            if (!result.has("ok")) McpJson.put(result, "ok", true);
            return result;
        } catch (IllegalArgumentException error) {
            String message = error.getMessage();
            return McpJson.error(message == null || message.isEmpty() ? "invalid arguments" : message);
        } catch (Throwable error) {
            Log.w(TAG, "tool " + tool.name() + " failed", error);
            String message = error.getMessage();
            return McpJson.error(tool.name() + " failed: "
                    + (message == null || message.isEmpty() ? error.getClass().getSimpleName() : message));
        }
    }
}
