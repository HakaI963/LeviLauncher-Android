package org.levimc.launcher.mcp.tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.mcp.SettingsBridge;

/** Settings tools over the persisted launcher preferences plus the MCP switches. */
public final class SettingsTools {
    private SettingsTools() {
    }

    /** Registers the settings domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new GetSettings(manager));
        registry.add(new SetSetting(manager));
    }

    /** {@code get_settings}. */
    static final class GetSettings extends AbstractMcpTool {
        GetSettings(McpServerManager manager) {
            super(manager, "get_settings",
                    "Reads every persisted launcher setting (FeatureSettings) plus the MCP block: "
                            + "enabled, running, endpoint, port, LAN and tool count. Use the "
                            + "writable list with set_setting.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            McpJson.put(json, "settings", SettingsBridge.asJson());
            JSONArray writable = new JSONArray();
            for (String name : SettingsBridge.writableNames()) writable.put(name);
            McpJson.put(json, "writable", writable);
            JSONObject mcp = manager.statusJson();
            McpJson.put(mcp, "lan", manager.isLanEnabled());
            McpJson.put(mcp, "port", manager.getPort());
            McpJson.put(mcp, "endpoint", manager.getEndpointUrl());
            McpJson.put(json, "mcp", mcp);
            return json;
        }
    }

    /** {@code set_setting}. */
    static final class SetSetting extends AbstractMcpTool {
        SetSetting(McpServerManager manager) {
            super(manager, "set_setting",
                    "Writes one launcher setting. Accepts any FeatureSettings property reported by "
                            + "get_settings, plus mcp.enabled, mcp.port and mcp.lan. Unknown names and "
                            + "wrong value types are rejected.",
                    McpJson.schema(McpJson.props()
                            .requiredString("key", "setting name")
                            .add("value", McpJson.string("new value; booleans as true/false"), true)
                            .done(), "key", "value"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            String key = requireString(arguments, "key").trim();
            Object value = arguments.opt("value");
            if (value == null || value == JSONObject.NULL) return McpJson.error("value is required");

            if (key.startsWith("mcp.")) return writeMcp(key, value);

            List<String> writable = SettingsBridge.writableNames();
            if (!writable.contains(key) && !writable.contains(decapitalize(key))) {
                return McpJson.error("unknown setting: " + key + "; writable: " + writable);
            }
            if (!SettingsBridge.write(key, value)) {
                return McpJson.error("cannot apply " + key + "=" + value + " (wrong type for this setting)");
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "key", key);
            McpJson.put(json, "value", String.valueOf(SettingsBridge.read(key)));
            McpJson.put(json, "persisted", true);
            return json;
        }

        private JSONObject writeMcp(String key, Object value) {
            String text = String.valueOf(value).trim();
            if ("mcp.enabled".equals(key)) {
                boolean enabled = truthy(text);
                manager.setEnabled(enabled);
                return McpJson.ok("enabled", enabled);
            }
            if ("mcp.lan".equals(key)) {
                boolean lan = truthy(text);
                manager.setLanEnabled(lan);
                return McpJson.ok("lan", lan);
            }
            if ("mcp.port".equals(key)) {
                int port;
                try {
                    port = Integer.parseInt(text);
                } catch (NumberFormatException error) {
                    return McpJson.error("mcp.port must be a number");
                }
                if (port < 1024 || port > 65535) return McpJson.error("mcp.port must be between 1024 and 65535");
                manager.setPort(port);
                return McpJson.ok("port", manager.getPort());
            }
            if ("mcp.rotate_token".equals(key)) {
                manager.rotateBearerToken();
                return McpJson.ok("rotated", true);
            }
            return McpJson.error("unknown MCP setting: " + key + "; use mcp.enabled, mcp.port, mcp.lan, mcp.rotate_token");
        }

        private boolean truthy(String text) {
            String lower = text.toLowerCase(java.util.Locale.US);
            return "true".equals(lower) || "1".equals(lower) || "on".equals(lower) || "yes".equals(lower);
        }

        private String decapitalize(String value) {
            if (value.isEmpty()) return value;
            return Character.toLowerCase(value.charAt(0)) + value.substring(1);
        }
    }
}
