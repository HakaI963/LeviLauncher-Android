package org.levimc.launcher.core.gamebridge;

/**
 * Callbacks the launcher can subscribe to through
 * {@link GameBridgeClient#addListener(GameBridgeListener)}.
 *
 * <p>Every callback is delivered on the main thread and a throwing listener never affects the
 * others. Listeners are held for the lifetime of the process, so remove them when a screen goes
 * away.
 */
public interface GameBridgeListener {

    /** The game process died (binder death); this is how a native crash surfaces in the launcher. */
    void onGameProcessDied();

    /** A Minecraft activity became available in the game process. */
    void onGameStarted();

    /** The binder connection to the game process is live and calls will be forwarded. */
    void onBridgeConnected();

    /** The binder connection is gone (rebinding starts automatically with backoff). */
    void onBridgeDisconnected();
}
