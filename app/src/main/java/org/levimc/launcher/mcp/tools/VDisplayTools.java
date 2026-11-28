package org.levimc.launcher.mcp.tools;

import android.graphics.Bitmap;

import org.json.JSONObject;

import java.util.Locale;

import org.levimc.launcher.core.vdisplay.VirtualDisplayManager;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.BitmapJson;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;

/** Virtual display tools, delegated to {@link VirtualDisplayManager}. */
public final class VDisplayTools {
    private VDisplayTools() {
    }

    /** Registers the virtual display tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new VDisplayStatus(manager));
        registry.add(new VDisplaySetMode(manager));
        registry.add(new VDisplayMove(manager));
        registry.add(new VDisplayResize(manager));
        registry.add(new VDisplayScreenshot(manager));
    }

    private static VirtualDisplayManager display(McpServerManager manager) {
        VirtualDisplayManager displayManager = VirtualDisplayManager.get(manager.context());
        if (displayManager == null) throw new IllegalStateException("virtual_display_unavailable");
        return displayManager;
    }

    private static String describeMode(VirtualDisplayManager displayManager) {
        try {
            VirtualDisplayManager.Mode mode = displayManager.getMode();
            return mode == null ? "off" : mode.name().toLowerCase(Locale.US);
        } catch (Throwable error) {
            return "unknown";
        }
    }

    /** {@code vdisplay_status}. */
    static final class VDisplayStatus extends AbstractMcpTool {
        VDisplayStatus(McpServerManager manager) {
            super(manager, "vdisplay_status",
                    "Status of the launcher's virtual display engine: supported, running, current "
                            + "mode and the raw manager status block.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            VirtualDisplayManager displayManager = display(manager);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "supported", displayManager.isSupported());
            McpJson.put(json, "running", displayManager.isRunning());
            McpJson.put(json, "mode", describeMode(displayManager));
            try {
                McpJson.put(json, "display_id", displayManager.getDisplayId());
            } catch (Throwable ignored) {
            }
            try {
                JSONObject status = displayManager.status();
                McpJson.put(json, "status", status == null ? JSONObject.NULL : status);
            } catch (Throwable error) {
                McpJson.put(json, "status_error", String.valueOf(error.getMessage()));
            }
            return json;
        }
    }

    /** {@code vdisplay_set_mode}. */
    static final class VDisplaySetMode extends AbstractMcpTool {
        VDisplaySetMode(McpServerManager manager) {
            super(manager, "vdisplay_set_mode",
                    "Switches the virtual display mode: off, fullscreen, window or floating.",
                    McpJson.schema(McpJson.props()
                            .add("mode", McpJson.enumeration("display mode", "off", "fullscreen", "window", "floating"), true)
                            .done(), "mode"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            VirtualDisplayManager displayManager = display(manager);
            String requested = requireString(arguments, "mode").trim().toUpperCase(Locale.US);
            VirtualDisplayManager.Mode mode;
            try {
                mode = VirtualDisplayManager.Mode.valueOf(requested);
            } catch (IllegalArgumentException error) {
                return McpJson.error("mode must be off, fullscreen, window or floating");
            }
            boolean applied = displayManager.setMode(mode);
            if (!applied) return McpJson.error("the virtual display refused mode " + requested.toLowerCase(Locale.US));
            JSONObject json = McpJson.ok();
            McpJson.put(json, "mode", describeMode(displayManager));
            McpJson.put(json, "running", displayManager.isRunning());
            return json;
        }
    }

    /** {@code vdisplay_move}. */
    static final class VDisplayMove extends AbstractMcpTool {
        VDisplayMove(McpServerManager manager) {
            super(manager, "vdisplay_move",
                    "Moves the floating virtual display window to x/y in screen pixels.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x", "window x", 0, 20000)
                            .requiredInteger("y", "window y", 0, 20000)
                            .done(), "x", "y"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            VirtualDisplayManager displayManager = display(manager);
            int x = intArg(arguments, "x", 0);
            int y = intArg(arguments, "y", 0);
            if (!displayManager.move(x, y)) return McpJson.error("the virtual display refused to move");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "x", x);
            McpJson.put(json, "y", y);
            return json;
        }
    }

    /** {@code vdisplay_resize}. */
    static final class VDisplayResize extends AbstractMcpTool {
        VDisplayResize(McpServerManager manager) {
            super(manager, "vdisplay_resize",
                    "Resizes the virtual display window in pixels.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("width", "window width", 160, 8192)
                            .requiredInteger("height", "window height", 160, 8192)
                            .done(), "width", "height"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            VirtualDisplayManager displayManager = display(manager);
            int width = clampedInt(arguments, "width", 1280, 160, 8192);
            int height = clampedInt(arguments, "height", 720, 160, 8192);
            if (!displayManager.resize(width, height)) return McpJson.error("the virtual display refused to resize");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "width", width);
            McpJson.put(json, "height", height);
            return json;
        }
    }

    /** {@code vdisplay_screenshot}. */
    static final class VDisplayScreenshot extends AbstractMcpTool {
        VDisplayScreenshot(McpServerManager manager) {
            super(manager, "vdisplay_screenshot",
                    "Captures the virtual display as a PNG (base64). This is the mirrored display, "
                            + "not the launcher window and not the game surface.",
                    McpJson.schema(McpJson.props()
                            .integer("max_width", "downscale the PNG to this width", 160, 4096)
                            .bool("include_base64", "return the PNG bytes (default true)")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            VirtualDisplayManager displayManager = display(manager);
            Bitmap bitmap = displayManager.capture();
            if (bitmap == null) return McpJson.error("the virtual display returned no image");
            JSONObject json = BitmapJson.encode(bitmap, clampedInt(arguments, "max_width", 720, 160, 4096),
                    boolArg(arguments, "include_base64", true));
            McpJson.put(json, "source", "virtual_display");
            McpJson.put(json, "mode", describeMode(displayManager));
            return json;
        }
    }
}
