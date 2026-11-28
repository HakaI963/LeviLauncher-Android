package org.levimc.launcher.mcp;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Tiny JSON helpers shared by every MCP tool.
 *
 * <p>{@code org.json} setters throw {@link org.json.JSONException}, which would drown every tool
 * in {@code try}/{@code catch}. These helpers swallow the impossible cases (putting into a
 * non-null object) so tool code stays short and readable.</p>
 */
public final class McpJson {
    private McpJson() {
    }

    /** A successful tool result. */
    public static JSONObject ok() {
        JSONObject json = new JSONObject();
        put(json, "ok", true);
        return json;
    }

    /** A successful tool result with one extra field. */
    public static JSONObject ok(String key, Object value) {
        JSONObject json = ok();
        put(json, key, value);
        return json;
    }

    /** A failed tool result; {@code message} is what the agent sees. */
    public static JSONObject error(String message) {
        JSONObject json = new JSONObject();
        put(json, "ok", false);
        put(json, "error", message == null || message.isEmpty() ? "unknown error" : message);
        return json;
    }

    /** Adds a field and returns the same object, for chaining. */
    public static JSONObject put(JSONObject target, String key, Object value) {
        if (target == null || key == null) return target;
        try {
            target.put(key, value == null ? JSONObject.NULL : value);
        } catch (Exception ignored) {
        }
        return target;
    }

    /** Adds a field and returns the same array, for chaining. */
    public static JSONArray put(JSONArray target, Object value) {
        if (target != null && value != null) target.put(value);
        return target;
    }

    // ------------------------------------------------------------- schemas

    /** An empty {@code {"type":"object"}} schema. */
    public static JSONObject schema() {
        JSONObject schema = new JSONObject();
        put(schema, "type", "object");
        put(schema, "properties", new JSONObject());
        return schema;
    }

    /** {@code {"type":"object"}} with the given properties and required names. */
    public static JSONObject schema(JSONObject properties, String... required) {
        JSONObject schema = schema();
        if (properties != null) put(schema, "properties", properties);
        if (required != null && required.length > 0) {
            JSONArray list = new JSONArray();
            for (String name : required) list.put(name);
            put(schema, "required", list);
        }
        put(schema, "additionalProperties", false);
        return schema;
    }

    /** Collects schema properties; {@code done()} returns the finished object schema. */
    public static final class Props {
        private final JSONObject properties = new JSONObject();
        private final JSONArray required = new JSONArray();

        /** Adds one property, marking it required when asked. */
        public Props add(String name, JSONObject definition, boolean isRequired) {
            put(properties, name, definition);
            if (isRequired) required.put(name);
            return this;
        }

        /** Adds an optional string property. */
        public Props string(String name, String description) {
            return add(name, McpJson.string(description), false);
        }

        /** Adds a required string property. */
        public Props requiredString(String name, String description) {
            return add(name, McpJson.string(description), true);
        }

        /** Adds an optional boolean property. */
        public Props bool(String name, String description) {
            return add(name, McpJson.bool(description), false);
        }

        /** Adds an optional integer property. */
        public Props integer(String name, String description, Integer min, Integer max) {
            return add(name, McpJson.integer(description, min, max), false);
        }

        /** Adds a required integer property. */
        public Props requiredInteger(String name, String description, Integer min, Integer max) {
            return add(name, McpJson.integer(description, min, max), true);
        }

        /** Adds an optional string property with a fixed value set. */
        public Props choice(String name, String description, String... values) {
            return add(name, McpJson.enumeration(description, values), false);
        }

        /** Builds the object schema. */
        public JSONObject done() {
            String[] requiredNames = new String[required.length()];
            for (int i = 0; i < required.length(); i++) requiredNames[i] = required.optString(i);
            JSONObject schema = schema(properties, requiredNames);
            return schema;
        }
    }

    /** New property collector. */
    public static Props props() {
        return new Props();
    }

    /** A string schema with an optional description. */
    public static JSONObject string(String description) {
        JSONObject json = new JSONObject();
        put(json, "type", "string");
        if (description != null && !description.isEmpty()) put(json, "description", description);
        return json;
    }

    /** A boolean schema. */
    public static JSONObject bool(String description) {
        JSONObject json = new JSONObject();
        put(json, "type", "boolean");
        if (description != null && !description.isEmpty()) put(json, "description", description);
        return json;
    }

    /** An integer schema with optional bounds. */
    public static JSONObject integer(String description, Integer min, Integer max) {
        JSONObject json = new JSONObject();
        put(json, "type", "integer");
        if (min != null) put(json, "minimum", min);
        if (max != null) put(json, "maximum", max);
        if (description != null && !description.isEmpty()) put(json, "description", description);
        return json;
    }

    /** A string schema restricted to {@code values}. */
    public static JSONObject enumeration(String description, String... values) {
        JSONObject json = string(description);
        JSONArray list = new JSONArray();
        for (String value : values) list.put(value);
        put(json, "enum", list);
        return json;
    }

    /** An array schema with the given item schema. */
    public static JSONObject array(String description, JSONObject items) {
        JSONObject json = new JSONObject();
        put(json, "type", "array");
        put(json, "items", items);
        if (description != null && !description.isEmpty()) put(json, "description", description);
        return json;
    }

    /** A free-form object schema (for manifest blobs). */
    public static JSONObject objectValue(String description) {
        JSONObject json = new JSONObject();
        put(json, "type", "object");
        if (description != null && !description.isEmpty()) put(json, "description", description);
        return json;
    }
}
