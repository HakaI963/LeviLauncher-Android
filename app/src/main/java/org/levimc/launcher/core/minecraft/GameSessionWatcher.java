package org.levimc.launcher.core.minecraft;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.levimc.launcher.core.gamebridge.GameProcessEvents;
import org.levimc.launcher.util.LauncherBackgroundController;
import org.levimc.launcher.util.LauncherStorage;

import java.io.File;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Turns {@code :game} process events into something the player can see.
 *
 * <p>Before the game was isolated, a Minecraft crash was also a launcher crash: Android dropped the
 * user on the home screen and there was nothing left to show. Now the launcher survives, so the
 * only thing that has to happen is a short, honest message plus a pointer to the crash log, while
 * the user is already back on the launcher home screen.
 *
 * <p>Only install this from the launcher process.
 */
public final class GameSessionWatcher {

    private static final AtomicReference<String> lastCrashLog = new AtomicReference<>(null);
    private static volatile long lastCrashMillis;

    private GameSessionWatcher() {
    }

    /** Registers the watcher. Idempotent; safe to call from {@code Application.onCreate}. */
    public static void install(Context context) {
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        GameRuntimeState.addListener((state, pid, detail) -> main.post(() -> {
            switch (state) {
                case GameProcessEvents.STATE_FINISHED:
                case GameProcessEvents.STATE_STOPPED:
                    LauncherBackgroundController.allowLauncherPlayback();
                    releaseVirtualDisplay(app);
                    break;
                case GameProcessEvents.STATE_CRASHED:
                case GameProcessEvents.STATE_LAUNCH_FAILED:
                    LauncherBackgroundController.allowLauncherPlayback();
                    releaseVirtualDisplay(app);
                    announceCrash(app, detail);
                    break;
                default:
                    break;
            }
        }));
    }

    /** Tears down a hosted virtual display once the game is gone, so no orphan window is left. */
    private static void releaseVirtualDisplay(Context context) {
        try {
            org.levimc.launcher.core.vdisplay.VirtualDisplayManager.get(context).releaseGameDisplay();
        } catch (Throwable ignored) {
        }
    }

    private static void announceCrash(Context context, String detail) {
        lastCrashMillis = System.currentTimeMillis();
        String logPath = newestCrashLog(context);
        lastCrashLog.set(logPath);
        String message;
        if (GameProcessEvents.STATE_CRASHED.equals(GameRuntimeState.getLastState())) {
            message = "Minecraft stopped unexpectedly. The launcher is still here.";
        } else {
            message = "Minecraft could not start.";
        }
        if (logPath != null) {
            message = message + " Log: " + new File(logPath).getName();
        }
        try {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show();
        } catch (Throwable ignored) {
        }
    }

    /** Newest file in the launcher's crash log directory, or null when the folder is empty. */
    public static String newestCrashLog(Context context) {
        try {
            File dir = LauncherStorage.getCrashLogsDir(context);
            if (dir == null || !dir.isDirectory()) {
                return null;
            }
            File[] files = dir.listFiles();
            if (files == null || files.length == 0) {
                return null;
            }
            File newest = null;
            for (File file : files) {
                if (!file.isFile()) {
                    continue;
                }
                if (newest == null || file.lastModified() > newest.lastModified()) {
                    newest = file;
                }
            }
            return newest == null ? null : newest.getAbsolutePath();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Path of the crash log produced by the most recent crash, if any. */
    public static String getLastCrashLog() {
        return lastCrashLog.get();
    }

    public static long getLastCrashMillis() {
        return lastCrashMillis;
    }

    /** Human readable one-liner for toolbars, dialogs and the MCP status tool. */
    public static String describe(Context context) {
        if (!GameRuntimeState.isCrashed()) {
            return GameRuntimeState.isRunning() ? "running" : "idle";
        }
        String log = lastCrashLog.get();
        return log == null ? "crashed" : "crashed (" + new File(log).getName() + ")";
    }

    /** Used by tests and by the MCP tool that acknowledges a crash. */
    public static void acknowledge() {
        lastCrashLog.set(null);
        GameRuntimeState.clearCrash();
    }

    /** Convenience for activities that want to react to the game having just died. */
    public static boolean wasGameCrashed() {
        return GameRuntimeState.isCrashed();
    }

    /** Currently visible activity, if the launcher process still has one. */
    public static boolean hasVisibleActivity(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }
}
