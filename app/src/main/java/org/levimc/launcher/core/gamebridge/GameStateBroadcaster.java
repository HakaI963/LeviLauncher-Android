package org.levimc.launcher.core.gamebridge;

import android.content.Context;
import android.content.IntentFilter;

/**
 * Thin facade over {@link GameProcessEvents} for game lifecycle announcements.
 *
 * <p>The launcher process subscribes to the {@code GAME_STATE} broadcast while the game process
 * (the only place {@link GameBridgeService} ever runs) publishes it. The action is explicit, the
 * intent carries the package name and receivers register with
 * {@code ContextCompat.RECEIVER_NOT_EXPORTED}, so no other app can forge a state.
 *
 * <p>This class exists so call sites do not have to know the concrete state constants; it forwards
 * to {@link GameProcessEvents}, which owns the action and extras.
 */
public final class GameStateBroadcaster {

    private GameStateBroadcaster() {
    }

    /**
     * Announces one raw state ({@code STARTED}, {@code FINISHED}, {@code CRASHED},
     * {@code STOPPED} or {@code LAUNCH_FAILED}) together with the current pid.
     *
     * @param context any context of the game process; {@code null} is ignored
     * @param state   one of the {@link GameProcessEvents} state constants
     */
    public static void send(Context context, String state) {
        GameProcessEvents.send(context, state);
    }

    /**
     * Announces one raw state with a human readable detail.
     *
     * @param context any context of the game process; {@code null} is ignored
     * @param state   one of the {@link GameProcessEvents} state constants
     * @param detail  free form detail such as a crash class or instance id
     */
    public static void send(Context context, String state, String detail) {
        GameProcessEvents.send(context, state, detail);
    }

    /** Announces that the game runtime started. */
    public static void sendStarted(Context context) {
        GameProcessEvents.send(context, GameProcessEvents.STATE_STARTED);
    }

    /** Announces that the game finished on purpose (the player closed it). */
    public static void sendFinished(Context context) {
        GameProcessEvents.send(context, GameProcessEvents.STATE_FINISHED);
    }

    /** Announces that the game crashed or its process died unexpectedly. */
    public static void sendCrashed(Context context, String detail) {
        GameProcessEvents.send(context, GameProcessEvents.STATE_CRASHED, detail);
    }

    /** Announces that something asked the game to stop. */
    public static void sendStopped(Context context) {
        GameProcessEvents.send(context, GameProcessEvents.STATE_STOPPED);
    }

    /** Returns the intent filter a launcher side receiver must register with. */
    public static IntentFilter filter() {
        return GameProcessEvents.filter();
    }
}
