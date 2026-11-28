package org.levimc.launcher.mcp.tools;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.util.LauncherStorage;

/** World and pack tools over the {@code games/com.mojang} content directories. */
public final class WorldTools {
    private static final int MAX_ENTRIES = 500;

    private WorldTools() {
    }

    /** Registers the world and pack tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new ListWorlds(manager));
        registry.add(new ListPacks(manager, "resource_packs", "list_resource_packs"));
        registry.add(new ListPacks(manager, "behavior_packs", "list_behavior_packs"));
        registry.add(new DeleteWorld(manager));
    }

    /** Every {@code com.mojang} directory the launcher may use, without duplicates. */
    static List<File> gameDataDirs(android.content.Context context, String instanceId) {
        List<File> dirs = new ArrayList<>();
        add(dirs, LauncherStorage.getSharedGameDataDir(context, true));
        add(dirs, LauncherStorage.getSharedGameDataDir(context, false));
        GameVersion version = Instances.find(context, instanceId);
        if (version != null) {
            add(dirs, LauncherStorage.getProfileGameDataDir(context, version.getStorageProfileId(), true));
            add(dirs, LauncherStorage.getProfileGameDataDir(context, version.getStorageProfileId(), false));
        }
        return dirs;
    }

    private static void add(List<File> dirs, File dir) {
        if (dir == null) return;
        for (File existing : dirs) {
            if (existing.getAbsolutePath().equals(dir.getAbsolutePath())) return;
        }
        dirs.add(dir);
    }

    private static String readShortText(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) Math.min(file.length(), 4096)];
            int read = in.read(buffer);
            if (read <= 0) return "";
            return new String(buffer, 0, read, StandardCharsets.UTF_8).trim();
        } catch (Exception error) {
            return "";
        }
    }

    private static long directorySize(File dir, int depth) {
        if (depth <= 0 || dir == null) return 0L;
        File[] children = dir.listFiles();
        if (children == null) return 0L;
        long total = 0L;
        for (File child : children) {
            total += child.isDirectory() ? directorySize(child, depth - 1) : child.length();
        }
        return total;
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }

    /** {@code list_worlds}. */
    static final class ListWorlds extends AbstractMcpTool {
        ListWorlds(McpServerManager manager) {
            super(manager, "list_worlds",
                    "Lists the Minecraft worlds found in the game data directories with their "
                            + "level name, folder, size and modification time.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance whose game data is inspected")
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONArray worlds = new JSONArray();
            for (File gameData : gameDataDirs(context, optionalString(arguments, "instance_id"))) {
                File worldsDir = new File(gameData, "worlds");
                File[] children = worldsDir.listFiles();
                if (children == null) continue;
                java.util.Arrays.sort(children, (left, right) ->
                        left.getName().compareToIgnoreCase(right.getName()));
                for (File world : children) {
                    if (!world.isDirectory() || worlds.length() >= MAX_ENTRIES) continue;
                    JSONObject entry = new JSONObject();
                    McpJson.put(entry, "folder", world.getName());
                    McpJson.put(entry, "level_name", readShortText(new File(world, "levelname.txt")));
                    McpJson.put(entry, "path", world.getAbsolutePath());
                    McpJson.put(entry, "game_data", gameData.getAbsolutePath());
                    McpJson.put(entry, "size", directorySize(world, 3));
                    McpJson.put(entry, "modified", world.lastModified());
                    worlds.put(entry);
                }
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "count", worlds.length());
            McpJson.put(json, "worlds", worlds);
            return json;
        }
    }

    /** {@code list_resource_packs} / {@code list_behavior_packs}. */
    static final class ListPacks extends AbstractMcpTool {
        private final String packDir;

        ListPacks(McpServerManager manager, String packDir, String toolName) {
            super(manager, toolName,
                    "Lists the " + packDir.replace('_', ' ') + " installed in the game data "
                            + "directories, with folder, size and manifest version when available.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance whose game data is inspected")
                            .done()), true);
            this.packDir = packDir;
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            JSONArray packs = new JSONArray();
            for (File gameData : gameDataDirs(context, optionalString(arguments, "instance_id"))) {
                File dir = new File(gameData, packDir);
                File[] children = dir.listFiles();
                if (children == null) continue;
                java.util.Arrays.sort(children, (left, right) ->
                        left.getName().compareToIgnoreCase(right.getName()));
                for (File pack : children) {
                    if (packs.length() >= MAX_ENTRIES) break;
                    JSONObject entry = new JSONObject();
                    McpJson.put(entry, "folder", pack.getName());
                    McpJson.put(entry, "type", pack.isDirectory() ? "directory" : "file");
                    McpJson.put(entry, "path", pack.getAbsolutePath());
                    McpJson.put(entry, "game_data", gameData.getAbsolutePath());
                    McpJson.put(entry, "size", pack.isDirectory() ? directorySize(pack, 2) : pack.length());
                    McpJson.put(entry, "modified", pack.lastModified());
                    if (pack.isDirectory()) {
                        String manifest = readShortText(new File(pack, "manifest.json"));
                        if (!manifest.isEmpty()) {
                            try {
                                McpJson.put(entry, "manifest", new JSONObject(manifest));
                            } catch (Exception error) {
                                McpJson.put(entry, "manifest", "invalid json");
                            }
                        }
                    }
                    packs.put(entry);
                }
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "kind", packDir);
            McpJson.put(json, "count", packs.length());
            McpJson.put(json, "packs", packs);
            return json;
        }
    }

    /** {@code delete_world}. */
    static final class DeleteWorld extends AbstractMcpTool {
        DeleteWorld(McpServerManager manager) {
            super(manager, "delete_world",
                    "Deletes one world folder. Requires confirm=true; the world must be matched by "
                            + "exact folder name inside a known worlds directory.",
                    McpJson.schema(McpJson.props()
                            .requiredString("folder", "world folder name")
                            .string("instance_id", "instance whose game data is searched")
                            .add("confirm", McpJson.bool("must be true"), true)
                            .done(), "folder", "confirm"));
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            if (!boolArg(arguments, "confirm", false)) return McpJson.error("confirm=true is required to delete");
            String folder = requireString(arguments, "folder");
            if (folder.contains("/") || folder.contains("\\") || folder.equals("..")) {
                return McpJson.error("folder must be a plain folder name");
            }
            for (File gameData : gameDataDirs(context, optionalString(arguments, "instance_id"))) {
                File world = new File(new File(gameData, "worlds"), folder);
                if (world.isDirectory()) {
                    deleteTree(world);
                    JSONObject json = McpJson.ok();
                    McpJson.put(json, "folder", folder);
                    McpJson.put(json, "path", world.getAbsolutePath());
                    McpJson.put(json, "deleted", !world.exists());
                    return json;
                }
            }
            return McpJson.error("world not found: " + folder);
        }
    }
}
