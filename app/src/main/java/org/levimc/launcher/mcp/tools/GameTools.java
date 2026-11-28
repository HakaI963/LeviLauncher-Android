package org.levimc.launcher.mcp.tools;

import android.graphics.Bitmap;

import org.json.JSONObject;

import org.levimc.launcher.core.gamebridge.GameBridge;
import org.levimc.launcher.core.gamebridge.GameBridgeClient;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.BitmapJson;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;

/**
 * Game tools: everything that acts on the Minecraft surface through the game bridge into the
 * {@code :game} process. These never touch the launcher UI; that is {@code tools/UiTools}.
 */
public final class GameTools {
    private static final int MAX_TEXT_LENGTH = 10000;

    private GameTools() {
    }

    /** Registers the game bridge tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new GameScreenshot(manager));
        registry.add(new GameTap(manager));
        registry.add(new GameSwipe(manager));
        registry.add(new GameKey(manager));
        registry.add(new GameText(manager));
        registry.add(new GamePid(manager));
        registry.add(new GameSurfaceSize(manager));
        registry.add(new GameLogTail(manager));
    }

    private static GameBridge bridge(McpServerManager manager) {
        GameBridge gameBridge = GameBridgeClient.get(manager.context());
        if (gameBridge == null) throw new IllegalStateException("game_bridge_unavailable");
        return gameBridge;
    }

    /** {@code game_screenshot}. */
    static final class GameScreenshot extends AbstractMcpTool {
        GameScreenshot(McpServerManager manager) {
            super(manager, "game_screenshot",
                    "Screenshots the Minecraft game surface through the game bridge and returns a "
                            + "PNG as base64. This is the in-game picture, not the launcher; use "
                            + "screenshot for the launcher UI.",
                    McpJson.schema(McpJson.props()
                            .integer("max_width", "downscale the PNG to this width", 160, 4096)
                            .bool("include_base64", "return the PNG bytes (default true)")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            GameBridge gameBridge = bridge(manager);
            if (!gameBridge.isGameRunning()) return McpJson.error("game_not_running");
            Bitmap bitmap = gameBridge.screenshot();
            if (bitmap == null) return McpJson.error("the game bridge returned no image");
            JSONObject json = BitmapJson.encode(bitmap, clampedInt(arguments, "max_width", 720, 160, 4096),
                    boolArg(arguments, "include_base64", true));
            McpJson.put(json, "source", "game");
            return json;
        }
    }

    /** {@code game_tap}. */
    static final class GameTap extends AbstractMcpTool {
        GameTap(McpServerManager manager) {
            super(manager, "game_tap",
                    "Taps the Minecraft surface at game coordinates through the game bridge.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x", "surface x", 0, 10000)
                            .requiredInteger("y", "surface y", 0, 10000)
                            .done(), "x", "y"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            GameBridge gameBridge = bridge(manager);
            int x = intArg(arguments, "x", 0);
            int y = intArg(arguments, "y", 0);
            if (!gameBridge.tap(x, y)) return McpJson.error("the game bridge rejected the tap (game not running?)");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "x", x);
            McpJson.put(json, "y", y);
            McpJson.put(json, "source", "game");
            return json;
        }
    }

    /** {@code game_swipe}. */
    static final class GameSwipe extends AbstractMcpTool {
        GameSwipe(McpServerManager manager) {
            super(manager, "game_swipe",
                    "Swipes across the Minecraft surface through the game bridge.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("x1", "start x", 0, 10000)
                            .requiredInteger("y1", "start y", 0, 10000)
                            .requiredInteger("x2", "end x", 0, 10000)
                            .requiredInteger("y2", "end y", 0, 10000)
                            .integer("duration_ms", "swipe duration", 30, 5000)
                            .done(), "x1", "y1", "x2", "y2"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            GameBridge gameBridge = bridge(manager);
            int x1 = intArg(arguments, "x1", 0);
            int y1 = intArg(arguments, "y1", 0);
            int x2 = intArg(arguments, "x2", 0);
            int y2 = intArg(arguments, "y2", 0);
            int duration = clampedInt(arguments, "duration_ms", 300, 30, 5000);
            if (!gameBridge.swipe(x1, y1, x2, y2, duration)) {
                return McpJson.error("the game bridge rejected the swipe (game not running?)");
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "from", new org.json.JSONArray().put(x1).put(y1));
            McpJson.put(json, "to", new org.json.JSONArray().put(x2).put(y2));
            McpJson.put(json, "duration_ms", duration);
            McpJson.put(json, "source", "game");
            return json;
        }
    }

    /** {@code game_key}. */
    static final class GameKey extends AbstractMcpTool {
        GameKey(McpServerManager manager) {
            super(manager, "game_key",
                    "Sends an Android key code to the Minecraft surface through the game bridge.",
                    McpJson.schema(McpJson.props()
                            .requiredInteger("key_code", "Android key code, e.g. 4 back, 66 enter", 1, 300)
                            .done(), "key_code"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            GameBridge gameBridge = bridge(manager);
            int keyCode = intArg(arguments, "key_code", 4);
            if (!gameBridge.key(keyCode)) return McpJson.error("the game bridge rejected the key");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "key_code", keyCode);
            return json;
        }
    }

    /** {@code game_text}. */
    static final class GameText extends AbstractMcpTool {
        GameText(McpServerManager manager) {
            super(manager, "game_text",
                    "Types text into the Minecraft text field through the game bridge.",
                    McpJson.schema(McpJson.props()
                            .requiredString("text", "text to type")
                            .done(), "text"));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            GameBridge gameBridge = bridge(manager);
            String text = arguments == null ? "" : arguments.optString("text", "");
            if (text.length() > MAX_TEXT_LENGTH) return McpJson.error("text is longer than " + MAX_TEXT_LENGTH);
            if (!gameBridge.text(text)) return McpJson.error("the game bridge rejected the text");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "length", text.length());
            return json;
        }
    }

    /** {@code game_pid}. */
    static final class GamePid extends AbstractMcpTool {
        GamePid(McpServerManager manager) {
            super(manager, "game_pid",
                    "Reports whether Minecraft is running and its process id, from the game bridge "
                            + "and from the activity manager.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            boolean available = false;
            int bridgePid = -1;
            boolean running = false;
            try {
                GameBridge gameBridge = GameBridgeClient.get(context);
                available = gameBridge != null && gameBridge.isBridgeAvailable();
                if (gameBridge != null) {
                    running = gameBridge.isGameRunning();
                    bridgePid = gameBridge.getGamePid();
                }
            } catch (Throwable error) {
                McpJson.put(json, "bridge_error", String.valueOf(error.getMessage()));
            }
            int processPid = Instances.gamePid(context);
            McpJson.put(json, "bridge_available", available);
            McpJson.put(json, "running", running || processPid > 0);
            McpJson.put(json, "pid", bridgePid > 0 ? bridgePid : processPid);
            McpJson.put(json, "bridge_pid", bridgePid);
            McpJson.put(json, "process_pid", processPid);
            return json;
        }
    }

    /** {@code game_surface_size}. */
    static final class GameSurfaceSize extends AbstractMcpTool {
        GameSurfaceSize(McpServerManager manager) {
            super(manager, "game_surface_size",
                    "Pixel size of the Minecraft surface as the game bridge sees it, which is the "
                            + "coordinate space of game_tap and game_swipe.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameBridge gameBridge = bridge(manager);
            int[] size = gameBridge.surfaceSize();
            JSONObject json = McpJson.ok();
            if (size == null || size.length < 2 || size[0] <= 0 || size[1] <= 0) {
                McpJson.put(json, "available", false);
                McpJson.put(json, "note", "the game surface is not ready");
                return json;
            }
            McpJson.put(json, "available", true);
            McpJson.put(json, "width", size[0]);
            McpJson.put(json, "height", size[1]);
            return json;
        }
    }

    /** {@code game_log_tail}. */
    static final class GameLogTail extends AbstractMcpTool {
        GameLogTail(McpServerManager manager) {
            super(manager, "game_log_tail",
                    "Recent Minecraft console/log lines as the game bridge buffers them.",
                    McpJson.schema(McpJson.props()
                            .integer("max_lines", "lines to return", 1, 2000)
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameBridge gameBridge = bridge(manager);
            int maxLines = clampedInt(arguments, "max_lines", 200, 1, 2000);
            String tail = gameBridge.gameLogTail(maxLines);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "lines", maxLines);
            McpJson.put(json, "log", tail == null ? "" : tail);
            return json;
        }
    }
}
