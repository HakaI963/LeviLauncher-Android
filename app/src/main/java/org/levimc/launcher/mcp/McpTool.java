package org.levimc.launcher.mcp;

import org.json.JSONObject;

/**
 * One MCP tool: its advertised name, description and JSON-Schema, plus the code that runs it.
 *
 * <p>Implementations live in the {@code mcp.tools} package, one class per domain, and must
 * return a JSON object with {@code "ok": true} on success or
 * {@link McpJson#error(String)} on failure. They run on the MCP worker thread.</p>
 */
public interface McpTool {

    /** Unique tool name, e.g. {@code list_mods}. */
    String name();

    /** One-paragraph description shown to the agent in {@code tools/list}. */
    String description();

    /** JSON Schema of the arguments object. */
    JSONObject inputSchema();

    /** True when the tool only reads state, advertised as {@code readOnlyHint}. */
    default boolean readOnly() {
        return false;
    }

    /** Runs the tool; may throw, the registry converts that into an error result. */
    JSONObject call(JSONObject arguments) throws Exception;
}
