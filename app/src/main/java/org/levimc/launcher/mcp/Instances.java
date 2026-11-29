package org.levimc.launcher.mcp;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.levimc.launcher.core.minecraft.MinecraftLauncher;
import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.core.versions.VersionManager;
import org.levimc.launcher.util.LauncherStorage;

/**
 * Shared instance (Minecraft profile) lookups for the tools.
 *
 * <p>{@link VersionManager} already discovers the installed package plus every custom version,
 * so the tools read it instead of re-implementing the scan.</p>
 */
public final class Instances {
    /** Process name suffix of the game process the Lead split into {@code :game}. */
    public static final String GAME_PROCESS_SUFFIX = ":game";

    private Instances() {
    }

    /** Installed version first, then custom versions. */
    public static List<GameVersion> all(Context context) {
        List<GameVersion> result = new ArrayList<>();
        try {
            VersionManager versions = VersionManager.get(context.getApplicationContext());
            result.addAll(versions.getInstalledVersions());
            result.addAll(versions.getCustomVersions());
        } catch (RuntimeException ignored) {
        }
        return result;
    }

    /** The version the launcher would launch now. */
    public static GameVersion selected(Context context) {
        try {
            return VersionManager.get(context.getApplicationContext()).getSelectedVersion();
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** Finds an instance by storage id, directory name, display name or package name. */
    public static GameVersion find(Context context, String id) {
        if (id == null || id.trim().isEmpty()) return selected(context);
        String wanted = id.trim();
        for (GameVersion version : all(context)) {
            if (wanted.equals(version.directoryName)
                    || wanted.equals(version.packageName)
                    || wanted.equals(version.displayName)
                    || wanted.equals(version.getStorageProfileId())) {
                return version;
            }
        }
        return null;
    }

    /** Storage profile id of the given version, falling back to the installed package id. */
    public static String profileId(GameVersion version) {
        return version == null ? LauncherStorage.INSTALLED_MINECRAFT_PROFILE_ID : version.getStorageProfileId();
    }

    /** Mods directory of the given version (created on demand), or {@code null}. */
    public static File modsDir(GameVersion version) {
        if (version == null || version.modsDir == null) return null;
        LauncherStorage.ensureDir(version.modsDir);
        return version.modsDir;
    }

    /** JSON summary of one version. */
    public static JSONObject toJson(Context context, GameVersion version) {
        JSONObject json = new JSONObject();
        if (version == null) return json;
        McpJson.put(json, "instance_id", version.getStorageProfileId());
        McpJson.put(json, "directory_name", version.directoryName);
        McpJson.put(json, "display_name", version.displayName);
        McpJson.put(json, "version", version.versionCode);
        McpJson.put(json, "package", version.packageName);
        McpJson.put(json, "installed", version.isInstalled);
        McpJson.put(json, "version_isolation", version.versionIsolation);
        McpJson.put(json, "launch_vertically", version.launchVertically);
        McpJson.put(json, "abi_list", version.abiList);
        McpJson.put(json, "needs_repair", version.needsRepair);
        McpJson.put(json, "path", version.versionDir == null ? "" : version.versionDir.getAbsolutePath());
        File mods = version.modsDir;
        McpJson.put(json, "mods_dir", mods == null ? "" : mods.getAbsolutePath());
        McpJson.put(json, "mods_count", mods == null || !mods.isDirectory() ? 0 : countModDirectories(mods));
        try {
            McpJson.put(json, "mod_menu_enabled", VersionManager.get(context.getApplicationContext())
                    .isInstanceModMenuEnabled(version));
        } catch (RuntimeException ignored) {
        }
        return json;
    }

    /** Every version as a JSON array. */
    public static JSONArray allJson(Context context) {
        JSONArray array = new JSONArray();
        for (GameVersion version : all(context)) array.put(toJson(context, version));
        return array;
    }

    /** {@code true} when {@code dir} looks like a mods folder with at least one mod. */
    private static int countModDirectories(File modsDir) {
        int count = 0;
        File[] children = modsDir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            if (child.isDirectory()) count++;
            else if (child.getName().toLowerCase(java.util.Locale.US).endsWith(".so")) count++;
        }
        return count;
    }

    /** PID of {@code <package>:game}, or -1 when the process is not running. */
    public static int gamePid(Context context) {
        // A bound bridge service alone keeps the ":game" process alive, so process existence is not
        // evidence that Minecraft is running. Only the game itself may claim that.
        if (!org.levimc.launcher.core.minecraft.GameRuntimeState.isRunning()) {
            return -1;
        }
        try {
            ActivityManager activityManager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (activityManager == null) return -1;
            String packageName = context.getPackageName();
            List<ActivityManager.RunningAppProcessInfo> processes = activityManager.getRunningAppProcesses();
            if (processes == null) return -1;
            for (ActivityManager.RunningAppProcessInfo process : processes) {
                if (process == null || process.processName == null) continue;
                if (process.processName.equals(packageName + GAME_PROCESS_SUFFIX)) return process.pid;
            }
        } catch (RuntimeException ignored) {
        }
        return -1;
    }

    /** Launcher version name, falling back to a placeholder. */
    public static String versionName(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "unknown" : info.versionName;
        } catch (Exception error) {
            return "unknown";
        }
    }

    /** True when the package class name the launcher uses for the game module is loadable. */
    static boolean hasGameModule() {
        try {
            Class.forName("com.mojang.minecraftpe.MainActivity");
            return true;
        } catch (Throwable error) {
            return false;
        }
    }

    /** Absolute path of the native game libraries of an instance, for the RE tools. */
    public static String libMinecraftPePath(Context context, GameVersion version) {
        String profileId = profileId(version);
        File abiDir = MinecraftLauncher.getRuntimeLibAbiDir(context.getApplicationContext(), profileId,
                MinecraftLauncher.getRuntimeAbi());
        File library = new File(abiDir, "libminecraftpe.so");
        return library.getAbsolutePath();
    }
}
