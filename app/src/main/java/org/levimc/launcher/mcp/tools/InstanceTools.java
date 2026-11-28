package org.levimc.launcher.mcp.tools;

import android.app.Activity;
import android.content.Intent;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.atomic.AtomicReference;

import org.levimc.launcher.core.gamebridge.GameBridge;
import org.levimc.launcher.core.gamebridge.GameBridgeClient;
import org.levimc.launcher.core.minecraft.MinecraftLauncher;
import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.ActivityTracker;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.util.LauncherStorage;

/** Minecraft instance (version profile) tools, including launching and stopping the game. */
public final class InstanceTools {
    private InstanceTools() {
    }

    /** Registers the instance domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new ListInstances(manager));
        registry.add(new GetInstance(manager));
        registry.add(new StoragePaths(manager));
        registry.add(new LaunchGame(manager));
        registry.add(new StopGame(manager));
        registry.add(new RestartGame(manager));
        registry.add(new GameStatus(manager));
    }

    /** Launches {@code version} through the launcher's own path on the UI thread. */
    private static JSONObject launchOnUiThread(GameVersion version, boolean modsEnabled) {
        final AtomicReference<Exception> failure = new AtomicReference<>();
        ActivityTracker.UiCall<String> result = ActivityTracker.runOnMain(() -> {
            Activity activity = ActivityTracker.getCurrent();
            if (activity == null) {
                throw new IllegalStateException("open the LeviLauncher window first, it must be in the foreground");
            }
            final String[] state = {"launching"};
            MinecraftLauncher launcher = new MinecraftLauncher(activity);
            launcher.launch(new Intent(), version, new MinecraftLauncher.LaunchCallback() {
                @Override
                public void onLaunchStarted() {
                    state[0] = "launch_requested";
                }

                @Override
                public void onLaunchFailed(Exception error) {
                    state[0] = "failed";
                    failure.set(error);
                }
            });
            return state[0];
        });
        if (!result.ok()) return McpJson.error(result.error);
        Exception error = failure.get();
        if (error != null) {
            String message = error.getMessage();
            return McpJson.error("launch failed: "
                    + (message == null || message.isEmpty() ? error.getClass().getSimpleName() : message));
        }
        JSONObject json = McpJson.ok();
        McpJson.put(json, "instance_id", version.getStorageProfileId());
        McpJson.put(json, "version", version.versionCode);
        McpJson.put(json, "display_name", version.displayName);
        McpJson.put(json, "state", result.value);
        McpJson.put(json, "mods_enabled_requested", modsEnabled);
        McpJson.put(json, "note", "the shared launch path always sets MODS_ENABLED=false; the preloader "
                + "still loads the mods enabled in the instance mods folder");
        return json;
    }

    /** {@code list_instances}. */
    static final class ListInstances extends AbstractMcpTool {
        ListInstances(McpServerManager manager) {
            super(manager, "list_instances",
                    "Lists every Minecraft instance the launcher knows: the installed Play Store "
                            + "package plus each custom (imported) version with its version code, "
                            + "storage id, path and mods folder.",
                    McpJson.schema(), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            JSONArray instances = Instances.allJson(context);
            McpJson.put(json, "count", instances.length());
            McpJson.put(json, "instances", instances);
            GameVersion selected = Instances.selected(context);
            McpJson.put(json, "selected", selected == null ? JSONObject.NULL : selected.getStorageProfileId());
            return json;
        }
    }

    /** {@code get_instance}. */
    static final class GetInstance extends AbstractMcpTool {
        GetInstance(McpServerManager manager) {
            super(manager, "get_instance",
                    "Details of one instance: version, package, isolation flags, path, mods folder "
                            + "and the resolved game-data directories. Omit instance_id for the "
                            + "currently selected instance.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "storage id or directory name; defaults to the selected instance")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "instance", Instances.toJson(context, version));
            String profileId = version.getStorageProfileId();
            boolean isolation = version.versionIsolation;
            JSONObject paths = new JSONObject();
            McpJson.put(paths, "files_internal",
                    LauncherStorage.getStorageFilesRoot(context, profileId, isolation, false).getAbsolutePath());
            McpJson.put(paths, "files_external",
                    LauncherStorage.getStorageFilesRoot(context, profileId, isolation, true).getAbsolutePath());
            McpJson.put(paths, "data_root",
                    LauncherStorage.getStorageDataRoot(context, profileId, isolation).getAbsolutePath());
            McpJson.put(paths, "cache_root",
                    LauncherStorage.getStorageCacheRoot(context, profileId, isolation).getAbsolutePath());
            McpJson.put(paths, "game_data",
                    LauncherStorage.getStorageGameDataDir(context, profileId, isolation, true).getAbsolutePath());
            McpJson.put(json, "paths", paths);
            return json;
        }
    }

    /** {@code instance_storage_paths}. */
    static final class StoragePaths extends AbstractMcpTool {
        StoragePaths(McpServerManager manager) {
            super(manager, "instance_storage_paths",
                    "Every directory one instance uses: internal/external files roots, data, cache, "
                            + "mods, metadata, game data (worlds and packs) and the extracted game "
                            + "libraries. Use these absolute paths with the file tools.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "storage id or directory name; defaults to the selected instance")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            String profileId = version.getStorageProfileId();
            boolean isolation = version.versionIsolation;
            JSONObject json = McpJson.ok();
            McpJson.put(json, "instance_id", profileId);
            McpJson.put(json, "version_isolation", isolation);

            JSONArray roots = new JSONArray();
            addPath(roots, "profile", LauncherStorage.getProfileFilesRoot(context, profileId, false));
            addPath(roots, "profile_external", LauncherStorage.getProfileFilesRoot(context, profileId, true));
            addPath(roots, "data", LauncherStorage.getProfileDataRoot(context, profileId));
            addPath(roots, "cache", LauncherStorage.getProfileCacheRoot(context, profileId));
            addPath(roots, "mods", LauncherStorage.getProfileModsDir(context, profileId));
            addPath(roots, "metadata", LauncherStorage.getProfileMetadataDir(context, profileId));
            addPath(roots, "game_data_internal", LauncherStorage.getProfileGameDataDir(context, profileId, false));
            addPath(roots, "game_data_external", LauncherStorage.getProfileGameDataDir(context, profileId, true));
            addPath(roots, "shared_game_data_external", LauncherStorage.getSharedGameDataDir(context, true));
            addPath(roots, "shared_game_data_internal", LauncherStorage.getSharedGameDataDir(context, false));
            addPath(roots, "game_libs",
                    MinecraftLauncher.getRuntimeLibAbiDir(context, profileId, MinecraftLauncher.getRuntimeAbi()));
            McpJson.put(json, "paths", roots);
            return json;
        }

        private void addPath(JSONArray array, String name, File dir) {
            if (dir == null) return;
            JSONObject entry = new JSONObject();
            McpJson.put(entry, "name", name);
            McpJson.put(entry, "path", dir.getAbsolutePath());
            McpJson.put(entry, "exists", dir.exists());
            array.put(entry);
        }
    }

    /** {@code launch_game}. */
    static final class LaunchGame extends AbstractMcpTool {
        LaunchGame(McpServerManager manager) {
            super(manager, "launch_game",
                    "Starts a Minecraft instance through the launcher's own launch path on the UI "
                            + "thread and reports the resulting state. The launcher window must be in "
                            + "the foreground. The Play Store verification, version checks and repair "
                            + "flow of the launcher still apply.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "storage id or directory name; defaults to the selected instance")
                            .bool("mods_enabled", "requested mods flag (the shared launch path keeps its own value)")
                            .done()));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            if (version.needsRepair) {
                return McpJson.error("instance_needs_repair: open the launcher and repair the libraries first");
            }
            int gamePid = Instances.gamePid(context);
            if (gamePid > 0) {
                return McpJson.error("game_already_running: pid " + gamePid + ", stop it first");
            }
            return launchOnUiThread(version, boolArg(arguments, "mods_enabled", false));
        }
    }

    /** {@code stop_game}. */
    static final class StopGame extends AbstractMcpTool {
        StopGame(McpServerManager manager) {
            super(manager, "stop_game",
                    "Stops the running Minecraft game process (:game) with SIGKILL. Never targets "
                            + "the launcher process itself. Fails with game_not_running when no game "
                            + "process exists.",
                    McpJson.schema());
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            int pid = gamePid();
            if (pid <= 0) return McpJson.error("game_not_running");
            if (pid == Process.myPid()) return McpJson.error("refusing to kill the launcher process");
            try {
                Process.sendSignal(pid, 9);
            } catch (Throwable error) {
                return failed("cannot signal the game process", error);
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "pid", pid);
            McpJson.put(json, "state", "killed");
            return json;
        }

        private int gamePid() {
            try {
                GameBridge bridge = GameBridgeClient.get(context);
                int pid = bridge.getGamePid();
                if (pid > 0) return pid;
            } catch (Throwable ignored) {
            }
            return Instances.gamePid(context);
        }
    }

    /** {@code restart_game}. */
    static final class RestartGame extends AbstractMcpTool {
        RestartGame(McpServerManager manager) {
            super(manager, "restart_game",
                    "Stops the running game process and launches the selected (or given) instance "
                            + "again once the old process is gone.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "storage id or directory name; defaults to the selected instance")
                            .bool("mods_enabled", "requested mods flag")
                            .done()));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version == null) return McpJson.error("instance not found");
            int pid = Instances.gamePid(context);
            if (pid > 0 && pid != Process.myPid()) {
                try {
                    Process.sendSignal(pid, 9);
                } catch (Throwable error) {
                    return failed("cannot stop the running game", error);
                }
                long deadline = System.currentTimeMillis() + 8000L;
                while (System.currentTimeMillis() < deadline && Instances.gamePid(context) > 0) {
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            JSONObject result = launchOnUiThread(version, boolArg(arguments, "mods_enabled", false));
            McpJson.put(result, "previous_pid", pid);
            return result;
        }
    }

    /** {@code game_status}. */
    static final class GameStatus extends AbstractMcpTool {
        GameStatus(McpServerManager manager) {
            super(manager, "game_status",
                    "Whether Minecraft is running: process id from the game bridge and from the "
                            + "activity manager, bridge availability, and whether the extracted "
                            + "libminecraftpe.so of the selected instance is present.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance whose native library is checked")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONObject json = McpJson.ok();
            int bridgePid = -1;
            boolean bridgeAvailable = false;
            boolean bridgeRunning = false;
            try {
                GameBridge bridge = GameBridgeClient.get(context);
                bridgeAvailable = bridge.isBridgeAvailable();
                bridgeRunning = bridge.isGameRunning();
                bridgePid = bridge.getGamePid();
            } catch (Throwable error) {
                McpJson.put(json, "bridge_error", String.valueOf(error.getMessage()));
            }
            int processPid = Instances.gamePid(context);
            McpJson.put(json, "running", bridgeRunning || processPid > 0);
            McpJson.put(json, "bridge_available", bridgeAvailable);
            McpJson.put(json, "bridge_pid", bridgePid);
            McpJson.put(json, "process_pid", processPid);
            GameVersion version = Instances.find(context, optionalString(arguments, "instance_id"));
            if (version != null) {
                String libPath = Instances.libMinecraftPePath(context, version);
                McpJson.put(json, "instance_id", version.getStorageProfileId());
                McpJson.put(json, "libminecraftpe", libPath);
                McpJson.put(json, "libminecraftpe_present", new File(libPath).isFile());
            }
            return json;
        }
    }
}
