package org.levimc.launcher.core.gamebridge;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import androidx.core.content.ContextCompat;

/**
 * Lifecycle events of the {@code :game} process.
 *
 * <p>The game runs in its own process so that a native crash inside {@code libminecraftpe.so}
 * cannot take the launcher down with it. That isolation means the launcher can no longer read the
 * game's in-memory state directly, so the game process announces what it is doing with an
 * app-internal broadcast. This class owns the action names, the receiver registration flags and
 * the small amount of plumbing both sides need.
 *
 * <p>Registered receivers must use {@link ContextCompat#RECEIVER_NOT_EXPORTED} so no other app can
 * inject fake game states.
 */
public final class GameProcessEvents {

    /** App-private broadcast: a Minecraft process changed state. */
    public static final String ACTION_GAME_STATE = "org.levimc.launcher.action.GAME_STATE";

    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_PID = "pid";
    public static final String EXTRA_DETAIL = "detail";
    public static final String EXTRA_INSTANCE = "instance";

    /** The game runtime started initialising in the game process. */
    public static final String STATE_STARTED = "STARTED";
    /** The player closed the game (or the activity was destroyed on purpose). */
    public static final String STATE_FINISHED = "FINISHED";
    /** The game crashed or the game process died unexpectedly. */
    public static final String STATE_CRASHED = "CRASHED";
    /** Something asked the game to stop. */
    public static final String STATE_STOPPED = "STOPPED";
    /** The runtime could not be prepared, so the game never started. */
    public static final String STATE_LAUNCH_FAILED = "LAUNCH_FAILED";

    private GameProcessEvents() {
    }

    /** Sends a game state announcement to the launcher process. Safe from any thread. */
    public static void send(Context context, String state) {
        send(context, state, null);
    }

    /** Sends a game state announcement with a human readable detail (crash class, instance id...). */
    public static void send(Context context, String state, String detail) {
        if (context == null || state == null) {
            return;
        }
        try {
            Intent intent = new Intent(ACTION_GAME_STATE);
            intent.setPackage(context.getPackageName());
            intent.putExtra(EXTRA_STATE, state);
            intent.putExtra(EXTRA_PID, android.os.Process.myPid());
            if (detail != null) {
                intent.putExtra(EXTRA_DETAIL, detail);
            }
            context.sendBroadcast(intent);
        } catch (Throwable ignored) {
            // A broadcast failure must never affect the game.
        }
    }

    /** Intent filter for receivers of {@link #ACTION_GAME_STATE}. */
    public static IntentFilter filter() {
        return new IntentFilter(ACTION_GAME_STATE);
    }
}
