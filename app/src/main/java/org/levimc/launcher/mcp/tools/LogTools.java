package org.levimc.launcher.mcp.tools;

import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.mcp.AbstractMcpTool;
import org.levimc.launcher.mcp.Instances;
import org.levimc.launcher.mcp.McpJson;
import org.levimc.launcher.mcp.McpServerManager;
import org.levimc.launcher.mcp.McpToolRegistry;
import org.levimc.launcher.util.LauncherStorage;

/** Log tools: logcat, crash logs, Minecraft's own logs and the native mod diagnostic breadcrumb. */
public final class LogTools {
    private static final int MAX_LOG_LINES = 2000;
    private static final int MAX_TEXT_BYTES = 256 * 1024;
    private static final long LOGCAT_TIMEOUT_MS = 15000L;
    private static final String MOD_DIAG_FILE = "levimod_diag.txt";

    private LogTools() {
    }

    /** Registers the log domain tools. */
    public static void register(McpToolRegistry registry, McpServerManager manager) {
        registry.add(new LogcatTail(manager));
        registry.add(new LogcatClear(manager));
        registry.add(new ListCrashLogs(manager));
        registry.add(new ReadCrashLog(manager));
        registry.add(new ReadGameLog(manager));
        registry.add(new ReadModDiag(manager));
    }

    // ---------------------------------------------------------------- helpers

    private static String runCommand(List<String> command, long timeoutMs) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        final java.lang.Process process = builder.start();
        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader bufferedReader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = bufferedReader.readLine()) != null) {
                    synchronized (output) {
                        output.append(line).append('\n');
                        if (output.length() > 8 * 1024 * 1024) {
                            output.setLength(0);
                            output.append("... output reset, the buffer grew past 8 MB ...\n");
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "mcp-logcat-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (process.isAlive()) process.destroy();
        try {
            reader.join(2000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        synchronized (output) {
            return output.toString();
        }
    }

    private static String readTextFile(File file, int maxBytes, JSONObject json) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(chunk)) > 0) {
                if (total + read > maxBytes) {
                    buffer.write(chunk, 0, Math.max(0, maxBytes - total));
                    McpJson.put(json, "truncated", true);
                    break;
                }
                buffer.write(chunk, 0, read);
                total += read;
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static JSONArray fileList(File dir, int limit) {
        JSONArray array = new JSONArray();
        File[] children = dir.listFiles();
        if (children == null) return array;
        List<File> files = new ArrayList<>(Arrays.asList(children));
        files.sort((left, right) -> Long.compare(right.lastModified(), left.lastModified()));
        for (int i = 0; i < files.size() && i < limit; i++) {
            File file = files.get(i);
            if (!file.isFile()) continue;
            JSONObject entry = new JSONObject();
            McpJson.put(entry, "name", file.getName());
            McpJson.put(entry, "path", file.getAbsolutePath());
            McpJson.put(entry, "size", file.length());
            McpJson.put(entry, "modified", file.lastModified());
            array.put(entry);
        }
        return array;
    }

    /** Directories that may hold Minecraft's own logs and debug dumps. */
    private static List<File> gameDataDirs(android.content.Context context, String instanceId) {
        List<File> dirs = new ArrayList<>();
        GameVersion version = Instances.find(context, instanceId);
        if (version != null) {
            dirs.add(LauncherStorage.getProfileGameDataDir(context, version.getStorageProfileId(), true));
            dirs.add(LauncherStorage.getProfileGameDataDir(context, version.getStorageProfileId(), false));
        }
        dirs.add(LauncherStorage.getSharedGameDataDir(context, true));
        dirs.add(LauncherStorage.getSharedGameDataDir(context, false));
        return dirs;
    }

    // ------------------------------------------------------------------ tools

    /** {@code logcat_tail}. */
    static final class LogcatTail extends AbstractMcpTool {
        LogcatTail(McpServerManager manager) {
            super(manager, "logcat_tail",
                    "Returns recent logcat lines (threadtime format) for the launcher process, "
                            + "the :game process or both, optionally filtered by tag and minimum "
                            + "priority. Line count is capped at 2000.",
                    McpJson.schema(McpJson.props()
                            .string("pid", "launcher, game, all (default) or a numeric pid")
                            .string("tag", "tag filter, case insensitive substring")
                            .choice("priority", "minimum priority", "V", "D", "I", "W", "E", "F")
                            .integer("max_lines", "lines to return", 1, MAX_LOG_LINES)
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            int maxLines = clampedInt(arguments, "max_lines", 300, 1, MAX_LOG_LINES);
            String tag = optionalString(arguments, "tag");
            String pidArg = optionalString(arguments, "pid");
            int launcherPid = Process.myPid();
            int gamePid = Instances.gamePid(context);

            List<Integer> pidFilter = new ArrayList<>();
            String requested = pidArg == null ? "all" : pidArg.trim().toLowerCase(Locale.US);
            if ("launcher".equals(requested) || "app".equals(requested)) {
                pidFilter.add(launcherPid);
            } else if ("game".equals(requested)) {
                if (gamePid > 0) pidFilter.add(gamePid);
            } else if (!requested.isEmpty() && Character.isDigit(requested.charAt(0))) {
                try {
                    pidFilter.add(Integer.parseInt(requested));
                } catch (NumberFormatException error) {
                    return McpJson.error("pid must be launcher, game, all or a number");
                }
            } else {
                pidFilter.add(launcherPid);
                if (gamePid > 0) pidFilter.add(gamePid);
            }
            if (pidFilter.isEmpty()) {
                return McpJson.error("game_not_running: the :game process does not exist");
            }

            List<String> command = new ArrayList<>();
            command.add("/system/bin/logcat");
            command.add("-d");
            command.add("-v");
            command.add("threadtime");
            command.add("-t");
            command.add(String.valueOf(Math.min(MAX_LOG_LINES * 4, maxLines * 8)));
            String raw = runCommand(command, LOGCAT_TIMEOUT_MS);
            String[] lines = raw.split("\n");
            ArrayDeque<String> tail = new ArrayDeque<>();
            String priority = optionalString(arguments, "priority");
            for (String line : lines) {
                if (line.isEmpty()) continue;
                if (!lineMatchesPid(line, pidFilter)) continue;
                if (tag != null && !lineTag(line).toLowerCase(Locale.US).contains(tag.toLowerCase(Locale.US))) continue;
                if (priority != null && !priorityAllows(linePriority(line), priority)) continue;
                if (tail.size() >= maxLines) tail.removeFirst();
                tail.addLast(line);
            }
            StringBuilder joined = new StringBuilder();
            for (String line : tail) joined.append(line).append('\n');
            JSONObject json = McpJson.ok();
            McpJson.put(json, "pids", new JSONArray(pidFilter));
            McpJson.put(json, "launcher_pid", launcherPid);
            McpJson.put(json, "game_pid", gamePid);
            McpJson.put(json, "lines", tail.size());
            McpJson.put(json, "truncated", lines.length >= Math.min(MAX_LOG_LINES * 4, maxLines * 8));
            McpJson.put(json, "logcat", joined.toString());
            return json;
        }

        private boolean lineMatchesPid(String line, List<Integer> pids) {
            String[] parts = splitColumns(line);
            if (parts.length < 3) return false;
            try {
                int pid = Integer.parseInt(parts[2]);
                return pids.contains(pid);
            } catch (NumberFormatException error) {
                return false;
            }
        }

        private String lineTag(String line) {
            String[] parts = splitColumns(line);
            return parts.length >= 6 ? parts[5] : "";
        }

        private String linePriority(String line) {
            String[] parts = splitColumns(line);
            return parts.length >= 5 ? parts[4] : "";
        }

        /** threadtime columns: date time pid tid priority tag. */
        private String[] splitColumns(String line) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) return new String[0];
            return trimmed.split("\\s+", 7);
        }

        private boolean priorityAllows(String value, String minimum) {
            String order = "VDIWEF";
            int actual = order.indexOf(value.isEmpty() ? 'V' : value.charAt(0));
            int required = order.indexOf(minimum.charAt(0));
            if (actual < 0 || required < 0) return true;
            return actual >= required;
        }
    }

    /** {@code logcat_clear}. */
    static final class LogcatClear extends AbstractMcpTool {
        LogcatClear(McpServerManager manager) {
            super(manager, "logcat_clear",
                    "Clears the logcat ring buffer. On builds where the app lacks the permission "
                            + "the tool reports the failure instead of pretending it worked.",
                    McpJson.schema());
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String output = runCommand(Arrays.asList("/system/bin/logcat", "-c"), 8000L);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "cleared", output.trim().isEmpty());
            if (!output.trim().isEmpty()) McpJson.put(json, "output", output.trim());
            return json;
        }
    }

    /** {@code list_crash_logs}. */
    static final class ListCrashLogs extends AbstractMcpTool {
        ListCrashLogs(McpServerManager manager) {
            super(manager, "list_crash_logs",
                    "Lists the crash logs the launcher wrote into its crash_logs directory, newest "
                            + "first, with size and modification time.",
                    McpJson.schema(McpJson.props()
                            .integer("max_entries", "maximum files to list", 1, 200)
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) {
            File dir = LauncherStorage.getCrashLogsDir(context);
            JSONObject json = McpJson.ok();
            McpJson.put(json, "dir", dir.getAbsolutePath());
            McpJson.put(json, "files", fileList(dir, clampedInt(arguments, "max_entries", 50, 1, 200)));
            return json;
        }
    }

    /** {@code read_crash_log}. */
    static final class ReadCrashLog extends AbstractMcpTool {
        ReadCrashLog(McpServerManager manager) {
            super(manager, "read_crash_log",
                    "Reads one crash log by file name (see list_crash_logs) or path. At most "
                            + "256 KB; use offset/limit to page through it.",
                    McpJson.schema(McpJson.props()
                            .add("name", McpJson.string("file name inside crash_logs"), false)
                            .string("path", "full path instead of name")
                            .integer("offset", "1-based first line", 1, null)
                            .integer("limit", "maximum lines", 1, 20000)
                            .done()));
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String name = optionalString(arguments, "name");
            String path = optionalString(arguments, "path");
            File file;
            if (path != null) {
                file = new File(path);
            } else if (name != null) {
                file = new File(LauncherStorage.getCrashLogsDir(context), name);
            } else {
                File dir = LauncherStorage.getCrashLogsDir(context);
                JSONArray recent = fileList(dir, 1);
                if (recent.length() == 0) return McpJson.error("no crash logs");
                file = new File(recent.getJSONObject(0).optString("path"));
            }
            if (!file.isFile()) return McpJson.error("crash log not found: " + file.getName());
            JSONObject json = McpJson.ok();
            McpJson.put(json, "name", file.getName());
            McpJson.put(json, "size", file.length());
            String text = readTextFile(file, MAX_TEXT_BYTES, json);
            return sliceLines(text, arguments, json);
        }
    }

    /** {@code read_gamelog}. */
    static final class ReadGameLog extends AbstractMcpTool {
        ReadGameLog(McpServerManager manager) {
            super(manager, "read_gamelog",
                    "Finds and reads Minecraft's own log files (logs/ and debug/ under the instance "
                            + "game data). Without a file name it reads the newest one.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance to search, defaults to the selected one")
                            .string("file", "file name to read")
                            .integer("limit", "maximum lines", 1, 20000)
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String instanceId = optionalString(arguments, "instance_id");
            String wanted = optionalString(arguments, "file");
            List<File> candidates = new ArrayList<>();
            for (File gameData : gameDataDirs(context, instanceId)) {
                collectCandidates(new File(gameData, "logs"), candidates);
                collectCandidates(new File(gameData, "debug"), candidates);
                collectCandidates(new File(gameData, "minecraftpe"), candidates);
            }
            if (candidates.isEmpty()) return McpJson.error("no Minecraft log files found under the game data");
            candidates.sort((left, right) -> Long.compare(right.lastModified(), left.lastModified()));
            File picked = null;
            if (wanted != null) {
                for (File candidate : candidates) {
                    if (candidate.getName().equalsIgnoreCase(wanted)) {
                        picked = candidate;
                        break;
                    }
                }
                if (picked == null) return McpJson.error("log file not found: " + wanted);
            } else {
                picked = candidates.get(0);
            }
            JSONObject json = McpJson.ok();
            McpJson.put(json, "name", picked.getName());
            McpJson.put(json, "path", picked.getAbsolutePath());
            McpJson.put(json, "size", picked.length());
            McpJson.put(json, "modified", picked.lastModified());
            JSONArray available = new JSONArray();
            for (int i = 0; i < candidates.size() && i < 40; i++) {
                JSONObject entry = new JSONObject();
                McpJson.put(entry, "name", candidates.get(i).getName());
                McpJson.put(entry, "path", candidates.get(i).getAbsolutePath());
                McpJson.put(entry, "modified", candidates.get(i).lastModified());
                available.put(entry);
            }
            McpJson.put(json, "available", available);
            String text = readTextFile(picked, MAX_TEXT_BYTES, json);
            return sliceLines(text, arguments, json);
        }

        private void collectCandidates(File dir, List<File> out) {
            if (dir == null || !dir.isDirectory()) return;
            File[] children = dir.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child.isFile() && child.length() > 0) out.add(child);
            }
        }
    }

    /** {@code read_mod_diag}. */
    static final class ReadModDiag extends AbstractMcpTool {
        ReadModDiag(McpServerManager manager) {
            super(manager, "read_mod_diag",
                    "Reads the native mod diagnostic breadcrumb (levimod_diag.txt) the mod template "
                            + "writes while preloader hooks load the mods of an instance.",
                    McpJson.schema(McpJson.props()
                            .string("instance_id", "instance to search, defaults to the selected one")
                            .integer("limit", "maximum lines", 1, 20000)
                            .done()), true);
        }

        @Override
        public JSONObject call(JSONObject arguments) throws Exception {
            String instanceId = optionalString(arguments, "instance_id");
            List<File> searchRoots = new ArrayList<>();
            GameVersion version = Instances.find(context, instanceId);
            if (version != null) {
                if (version.versionDir != null) searchRoots.add(version.versionDir);
                if (version.modsDir != null) searchRoots.add(version.modsDir);
                searchRoots.add(LauncherStorage.getProfileGameDataDir(context, version.getStorageProfileId(), true));
                searchRoots.add(LauncherStorage.getProfileDataRoot(context, version.getStorageProfileId()));
            }
            searchRoots.addAll(gameDataDirs(context, instanceId));
            searchRoots.add(LauncherStorage.getTargetAppRoot(context));
            File found = findFile(searchRoots, MOD_DIAG_FILE, 3);
            if (found == null) return McpJson.error("levimod_diag.txt not found under the instance directories");
            JSONObject json = McpJson.ok();
            McpJson.put(json, "path", found.getAbsolutePath());
            McpJson.put(json, "size", found.length());
            McpJson.put(json, "modified", found.lastModified());
            String text = readTextFile(found, MAX_TEXT_BYTES, json);
            return sliceLines(text, arguments, json);
        }

        private File findFile(List<File> roots, String name, int depth) {
            for (File root : roots) {
                File direct = new File(root, name);
                if (direct.isFile()) return direct;
            }
            for (File root : roots) {
                File nested = searchNested(root, name, depth);
                if (nested != null) return nested;
            }
            return null;
        }

        private File searchNested(File dir, String name, int depth) {
            if (depth <= 0 || dir == null || !dir.isDirectory()) return null;
            File direct = new File(dir, name);
            if (direct.isFile()) return direct;
            File[] children = dir.listFiles();
            if (children == null) return null;
            for (File child : children) {
                if (child.isDirectory()) {
                    File nested = searchNested(child, name, depth - 1);
                    if (nested != null) return nested;
                }
            }
            return null;
        }
    }

    /** Applies offset/limit to a text blob and stores it in {@code json}. */
    private static JSONObject sliceLines(String text, JSONObject arguments, JSONObject json) {
        String[] lines = text.split("\n", -1);
        // This helper is static and lives on the container class, so it cannot use the protected
        // static helpers that AbstractMcpTool gives its subclasses.
        int offset = Math.max(1, arguments == null ? 1 : arguments.optInt("offset", 1));
        int limit = Math.min(20000, Math.max(1, arguments == null ? 2000 : arguments.optInt("limit", 2000)));
        McpJson.put(json, "total_lines", lines.length);
        int start = Math.min(offset - 1, lines.length);
        int end = Math.min(start + limit, lines.length);
        StringBuilder selected = new StringBuilder();
        for (int i = start; i < end; i++) {
            selected.append(lines[i]);
            if (i < end - 1) selected.append('\n');
        }
        McpJson.put(json, "offset", offset);
        McpJson.put(json, "returned_lines", end - start);
        McpJson.put(json, "content", selected.toString());
        return json;
    }
}
