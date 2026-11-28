package org.levimc.launcher.mcp;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.levimc.launcher.util.LauncherStorage;

/**
 * Turns tool-supplied path strings into files inside an explicit allow-list of roots.
 *
 * <p>Paths are either {@code @root/relative} (see {@link #describe()}) or absolute; absolute
 * paths must still live under one of the roots. Everything is canonicalized before the check,
 * so {@code ..} segments cannot escape and symlinked roots stay usable.</p>
 */
public final class PathResolver {

    /** One allowed location. */
    public static final class Root {
        public final String name;
        public final String prefix;
        public final File dir;

        Root(String name, String prefix, File dir) {
            this.name = name;
            this.prefix = prefix;
            this.dir = dir;
        }

        /** Absolute path of the root, or empty when the platform has no such directory. */
        public String path() {
            return dir == null ? "" : dir.getAbsolutePath();
        }
    }

    private final List<Root> roots;

    /** Snapshot of the roots for the current app state (profiles change at runtime). */
    public PathResolver(Context context) {
        this.roots = Collections.unmodifiableList(collect(context));
    }

    /** Every allowed root, in display order. */
    public List<Root> roots() {
        return roots;
    }

    /** JSON form used by {@code list_roots}. */
    public JSONArray describe() {
        JSONArray array = new JSONArray();
        for (Root root : roots) {
            JSONObject entry = new JSONObject();
            McpJson.put(entry, "name", root.name);
            McpJson.put(entry, "prefix", root.prefix);
            McpJson.put(entry, "path", root.path());
            McpJson.put(entry, "exists", root.dir != null && root.dir.exists());
            array.put(entry);
        }
        return array;
    }

    /**
     * Resolves a tool path. {@code path} may be {@code @root}, {@code @root/sub/dir}, an
     * absolute path under a root, or a path relative to the app root.
     *
     * @throws IllegalArgumentException when the path is empty, malformed or outside every root
     */
    public File resolve(String path) {
        if (path == null || path.trim().isEmpty()) {
            throw new IllegalArgumentException("path is required");
        }
        String value = path.trim();
        File candidate;
        if (value.startsWith("@")) {
            Root root = matchPrefix(value);
            if (root == null) throw new IllegalArgumentException("unknown root in path: " + value);
            String rest = value.substring(root.prefix.length());
            while (rest.startsWith("/") || rest.startsWith("\\")) rest = rest.substring(1);
            candidate = rest.isEmpty() ? root.dir : new File(root.dir, rest);
        } else {
            File given = new File(value);
            if (given.isAbsolute()) {
                candidate = given;
            } else {
                Root appRoot = roots.isEmpty() ? null : roots.get(0);
                if (appRoot == null || appRoot.dir == null) {
                    throw new IllegalArgumentException("no app root is available");
                }
                candidate = new File(appRoot.dir, value);
            }
        }
        return verify(candidate);
    }

    /** Same as {@link #resolve(String)} but returns {@code null} for an unusable path. */
    public File tryResolve(String path) {
        try {
            return resolve(path);
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** Path of {@code file} relative to its root, for display. */
    public String display(File file) {
        if (file == null) return "";
        String absolute = file.getAbsolutePath();
        for (Root root : roots) {
            String base = root.path();
            if (!base.isEmpty() && absolute.startsWith(base) && absolute.length() > base.length()) {
                String rest = absolute.substring(base.length());
                while (rest.startsWith(File.separator)) rest = rest.substring(1);
                return root.prefix + "/" + rest.replace(File.separatorChar, '/');
            }
        }
        return absolute;
    }

    private Root matchPrefix(String value) {
        Root best = null;
        for (Root root : roots) {
            if (value.equals(root.prefix) || value.startsWith(root.prefix + "/")) {
                if (best == null || root.prefix.length() > best.prefix.length()) best = root;
            }
        }
        return best;
    }

    private File verify(File candidate) {
        File canonical;
        try {
            canonical = candidate.getCanonicalFile();
        } catch (IOException error) {
            throw new IllegalArgumentException("cannot resolve path: " + error.getMessage());
        }
        for (Root root : roots) {
            if (root.dir == null) continue;
            File base;
            try {
                base = root.dir.getCanonicalFile();
            } catch (IOException error) {
                continue;
            }
            String basePath = base.getAbsolutePath();
            String target = canonical.getAbsolutePath();
            if (target.equals(basePath) || target.startsWith(basePath + File.separator)) {
                return canonical;
            }
        }
        throw new IllegalArgumentException("path is outside every allowed root: " + candidate.getPath());
    }

    private static List<Root> collect(Context context) {
        List<Root> result = new ArrayList<>();
        Context app = context.getApplicationContext();
        add(result, "app", "@app", LauncherStorage.getTargetAppRoot(app));
        add(result, "files", "@files", app.getFilesDir());
        add(result, "cache", "@cache", app.getCacheDir());
        add(result, "crash_logs", "@crash_logs", LauncherStorage.getCrashLogsDir(app));
        add(result, "backups", "@backups", LauncherStorage.getBackupsRoot(app));

        File minecraftRoot = LauncherStorage.getMinecraftRoot(app);
        add(result, "minecraft", "@minecraft", minecraftRoot);
        File[] profiles = minecraftRoot.listFiles();
        if (profiles != null) {
            java.util.Arrays.sort(profiles, (left, right) ->
                    left.getName().compareToIgnoreCase(right.getName()));
            for (File profile : profiles) {
                if (!profile.isDirectory()) continue;
                String id = profile.getName();
                add(result, "profile:" + id, "@profile:" + id, profile);
                add(result, "mods:" + id, "@mods:" + id, new File(profile, LauncherStorage.PROFILE_MODS_DIR));
                add(result, "data:" + id, "@data:" + id, LauncherStorage.getProfileDataRoot(app, id));
                add(result, "cache:" + id, "@cache:" + id, LauncherStorage.getProfileCacheRoot(app, id));
                add(result, "metadata:" + id, "@metadata:" + id, LauncherStorage.getProfileMetadataDir(app, id));
                add(result, "gamedata:" + id, "@gamedata:" + id, new File(profile,
                        LauncherStorage.EXTERNAL_STORAGE_DIR + File.separator + LauncherStorage.GAME_DATA_RELATIVE_PATH));
            }
        }
        add(result, "gamedata_shared", "@gamedata_shared", LauncherStorage.getSharedGameDataDir(app, true));
        add(result, "gamedata_shared_internal", "@gamedata_shared_internal",
                LauncherStorage.getSharedGameDataDir(app, false));

        File[] mediaDirs = app.getExternalMediaDirs();
        if (mediaDirs != null) {
            for (int i = 0; i < mediaDirs.length; i++) {
                add(result, "media" + (i == 0 ? "" : "_" + i), "@media" + (i == 0 ? "" : "_" + i), mediaDirs[i]);
            }
        }
        File[] externalFilesDirs = app.getExternalFilesDirs(null);
        if (externalFilesDirs != null) {
            for (int i = 0; i < externalFilesDirs.length; i++) {
                add(result, "ext_files" + (i == 0 ? "" : "_" + i), "@ext_files" + (i == 0 ? "" : "_" + i),
                        externalFilesDirs[i]);
            }
        }
        return result;
    }

    private static void add(List<Root> roots, String name, String prefix, File dir) {
        if (dir == null) return;
        for (Root existing : roots) {
            if (existing.dir != null && existing.dir.equals(dir)) return;
        }
        roots.add(new Root(name, prefix, dir));
    }
}
