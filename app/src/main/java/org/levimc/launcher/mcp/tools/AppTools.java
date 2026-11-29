package org.levimc.launcher.mcp.tools;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.File;
import java.util.List;

import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.mcp.SettingsBridge;

/** Launcher-level tools: overall status and the capability probe. */
public final class AppTools {
    private AppTools() {
    }

    /** Registers the app domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new AppStatus(manager));
        registry.add(new Capabilities(manager));
    }

    /** {@code app_status}: process, version, uptime, game state and a settings summary. */
    static final class AppStatus extends AbstractMcpTool {
        AppStatus(McpServerManager manager) {
            super(manager, "app_status",
                    "Status of the LeviLauncher process: pid and process name, version, uptime, "
                            + "memory, whether the Minecraft game process is running, and the persisted "
                            + "launcher settings. Start here to learn where you are.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            McpJson.put(json, "process", processName());
            McpJson.put(json, "pid", Process.myPid());
            McpJson.put(json, "version", Instances.versionName(context));
            McpJson.put(json, "package", context.getPackageName());
            McpJson.put(json, "uptime_ms", uptimeMillis());
            McpJson.put(json, "device", McpServerManager.deviceSummary());
            McpJson.put(json, "mcp", manager.statusJson());

            int gamePid = Instances.gamePid(context);
            JSONObject game = new JSONObject();
            McpJson.put(game, "running", gamePid > 0);
            McpJson.put(game, "pid", gamePid);
            McpJson.put(game, "process", Instances.GAME_PROCESS_SUFFIX);
            McpJson.put(json, "game", game);

            McpJson.put(json, "settings", SettingsBridge.asJson());
            McpJson.put(json, "tool_count", manager.listToolNames().size());

            Runtime runtime = Runtime.getRuntime();
            JSONObject memory = new JSONObject();
            McpJson.put(memory, "total_bytes", runtime.totalMemory());
            McpJson.put(memory, "free_bytes", runtime.freeMemory());
            McpJson.put(memory, "max_bytes", runtime.maxMemory());
            McpJson.put(json, "memory", memory);
            return json;
        }

        private String processName() {
            try {
                String name = android.app.Application.getProcessName();
                return name == null ? context.getPackageName() : name;
            } catch (Throwable ignored) {
                return context.getPackageName();
            }
        }

        private long uptimeMillis() {
            try {
                return SystemClock.elapsedRealtime() - Process.getStartUptimeMillis();
            } catch (Throwable ignored) {
                return 0L;
            }
        }
    }

    /** {@code get_capabilities}: which subsystems this build actually provides. */
    static final class Capabilities extends AbstractMcpTool {
        Capabilities(McpServerManager manager) {
            super(manager, "get_capabilities",
                    "Lists the subsystems this build exposes: the MCP endpoint itself, the game "
                            + "bridge into the :game process, the virtual display engine, the launcher "
                            + "UI automation and whether a root shell looks available. Probe the class "
                            + "presence at runtime, so a build without a subsystem reports false.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            JSONObject mcp = new JSONObject();
            McpJson.put(mcp, "available", true);
            McpJson.put(mcp, "running", manager.isRunning());
            McpJson.put(mcp, "endpoint", manager.getEndpointUrl());
            McpJson.put(mcp, "protocol_versions", new org.json.JSONArray(
                    org.levimc.launcher.mcp.McpServer.SUPPORTED_PROTOCOLS));
            McpJson.put(json, "mcp", mcp);

            JSONObject bridge = new JSONObject();
            boolean bridgeClass = classPresent("org.levimc.launcher.core.gamebridge.GameBridgeClient");
            int gamePid = Instances.gamePid(context);
            McpJson.put(bridge, "available", bridgeClass);
            McpJson.put(bridge, "game_process_running", gamePid > 0);
            McpJson.put(bridge, "game_pid", gamePid);
            McpJson.put(json, "game_bridge", bridge);

            JSONObject vdisplay = new JSONObject();
            McpJson.put(vdisplay, "available", classPresent("org.levimc.launcher.core.vdisplay.VirtualDisplayManager"));
            McpJson.put(json, "virtual_display", vdisplay);

            JSONObject ui = new JSONObject();
            McpJson.put(ui, "available", true);
            McpJson.put(ui, "activity_tracking", org.levimc.launcher.mcp.ActivityTracker.getCurrent() != null);
            McpJson.put(json, "launcher_ui", ui);

            JSONObject root = new JSONObject();
            McpJson.put(root, "su_present", suPresent());
            McpJson.put(json, "root", root);

            JSONObject device = new JSONObject();
            McpJson.put(device, "sdk", Build.VERSION.SDK_INT);
            org.json.JSONArray abis = new org.json.JSONArray();
            for (String abi : Build.SUPPORTED_ABIS) {
                abis.put(abi);
            }
            McpJson.put(device, "supported_abis", abis);
            McpJson.put(json, "device", device);
            return json;
        }

        private boolean classPresent(String name) {
            try {
                Class.forName(name);
                return true;
            } catch (Throwable error) {
                return false;
            }
        }

        private boolean suPresent() {
            String[] candidates = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                    "/debug_ramdisk/su", "/data/adb/magisk/magisk"};
            for (String candidate : candidates) {
                if (new File(candidate).exists()) return true;
            }
            return false;
        }
    }
}
