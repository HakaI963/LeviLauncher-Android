package org.levimc.launcher.core.minecraft;

import android.app.Activity;
import android.content.Context;
import org.levimc.launcher.util.LauncherBackgroundController;

import java.lang.ref.WeakReference;

public final class MinecraftActivityState {
    /**
     * The game activity now lives in the {@code :game} process, so these statics only describe the
     * process that owns them. The launcher process asks {@link GameRuntimeState} instead.
     */
    private static final boolean GAME_PROCESS = detectGameProcess();
    private static volatile boolean running = false;
    private static volatile boolean resumed = false;
    private static WeakReference<Activity> currentActivityRef;

    private MinecraftActivityState() {}

    public static void onCreated(Activity activity) {
        running = true;
        currentActivityRef = new WeakReference<>(activity);
    }

    public static void onResumed() {
        resumed = true;
    }

    public static void onResumed(Activity activity) {
        resumed = true;
    }

    public static void onPaused() {
        resumed = false;
    }

    public static void onPaused(Activity activity) {
        resumed = false;
    }

    public static void onDestroyed() {
        running = false;
        resumed = false;
        currentActivityRef = null;
        LauncherBackgroundController.allowLauncherPlayback();
    }

    public static void onDestroyed(Activity activity) {
        running = false;
        resumed = false;
        currentActivityRef = null;
        LauncherBackgroundController.allowLauncherPlayback();
    }

    private static boolean detectGameProcess() {
        try {
            String name = android.app.Application.getProcessName();
            return name != null && name.endsWith(":game");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True while Minecraft runs, from either process. */
    public static boolean isRunning() {
        return GAME_PROCESS ? running : GameRuntimeState.isRunning();
    }

    public static boolean isRunning(Context context) {
        return isRunning();
    }

    public static boolean isResumed() {
        return GAME_PROCESS ? resumed : GameRuntimeState.isRunning();
    }

    public static boolean isResumed(Context context) {
        return isResumed();
    }

    public static Activity getCurrentActivity() {
        return currentActivityRef != null ? currentActivityRef.get() : null;
    }
}
