/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import org.levimc.launcher.core.minecraft.MinecraftLauncher;
import org.levimc.launcher.core.minecraft.MinecraftLoadingActivity;
import org.levimc.launcher.core.versions.GameVersion;
import org.levimc.launcher.core.versions.VersionManager;

/**
 * Launches the existing Minecraft entry classes onto the virtual display and stops them again.
 *
 * <p>Ported from the reference project's {@code am start --display} launch action, re-expressed
 * with {@link ActivityOptions#setLaunchDisplayId} because the hosted game is LeviLauncher's own
 * activity in the {@code :game} process — no root needed, and no second game activity is created.
 */
final class VDisplayGameHost {

    private static final String TAG = "VDisplayGameHost";
    private static final String GAME_PROCESS_SUFFIX = ":game";

    private VDisplayGameHost() {
    }

    /** Returns null on success, otherwise a stable error code. */
    static String launchOnDisplay(Context context, Activity host, int displayId) {
        if (displayId <= 0) return "NO_VIRTUAL_DISPLAY";
        try {
            GameVersion version = selectedVersion(context);
            if (version == null) return "NO_SELECTED_VERSION";

            Intent intent = new Intent();
            intent.setClassName(context.getPackageName(), MinecraftLoadingActivity.class.getName());
            intent.putExtra(MinecraftLauncher.EXTRA_GAME_VERSION, version);
            intent.putExtra("MINECRAFT_VERSION", version.versionCode);
            intent.putExtra("MINECRAFT_VERSION_DIR", version.directoryName);
            intent.putExtra("IS_INSTALLED", version.isInstalled);
            intent.putExtra("VERSION_ISOLATION", version.versionIsolation);
            intent.putExtra("LAUNCH_VERTICALLY", version.launchVertically);
            intent.putExtra("MC_PATH", version.versionDir == null ? "" : version.versionDir.getAbsolutePath());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);

            Bundle options = launchOptions(displayId);
            if (host != null && !host.isFinishing()) {
                host.startActivity(intent, options);
            } else {
                context.startActivity(intent, options);
            }
            return null;
        } catch (Throwable failure) {
            Log.w(TAG, "launch on display failed", failure);
            String code = VirtualDisplayManager.code(failure);
            return "LAUNCH_FAILED".equals(code) ? "GAME_LAUNCH_FAILED" : code;
        }
    }

    private static Bundle launchOptions(int displayId) {
        ActivityOptions options = ActivityOptions.makeBasic();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            options.setLaunchDisplayId(displayId);
        }
        return options.toBundle();
    }

    /**
     * Stops the hosted game. Both processes share a UID, so the launcher may end the
     * {@code :game} process itself; root is only a last resort.
     */
    static void finishHostedGame(Context context, boolean privileged) {
        int pid = gameProcessId(context);
        if (pid > 0) {
            try {
                Process.killProcess(pid);
                return;
            } catch (Throwable failure) {
                Log.w(TAG, "kill game process failed", failure);
            }
        }
        if (privileged) {
            String output = RootShell.run("/system/bin/ps -A -o PID,NAME", 4000);
            for (String line : output.split("\n")) {
                if (!line.contains(GAME_PROCESS_SUFFIX)) continue;
                String trimmed = line.trim();
                int space = trimmed.indexOf(' ');
                if (space <= 0) continue;
                String pidText = trimmed.substring(0, space);
                try {
                    RootShell.run("/system/bin/kill -9 " + Integer.parseInt(pidText.trim()), 3000);
                } catch (Throwable ignored) {
                    // Not a numeric PID.
                }
            }
        }
    }

    static boolean isGameRunning(Context context) {
        return gameProcessId(context) > 0;
    }

    private static int gameProcessId(Context context) {
        try {
            ActivityManager manager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) return 0;
            for (ActivityManager.RunningAppProcessInfo info : manager.getRunningAppProcesses()) {
                if (info == null || info.processName == null) continue;
                if (info.processName.endsWith(GAME_PROCESS_SUFFIX)) return info.pid;
            }
        } catch (Throwable failure) {
            Log.w(TAG, "process lookup failed", failure);
        }
        return 0;
    }

    private static GameVersion selectedVersion(Context context) {
        try {
            VersionManager manager = VersionManager.getIfInitialized();
            if (manager == null) manager = VersionManager.get(context);
            return manager == null ? null : manager.getSelectedVersion();
        } catch (Throwable failure) {
            Log.w(TAG, "version lookup failed", failure);
            return null;
        }
    }
}
