package org.levimc.launcher.core.gamebridge;

/**
 * The binder facing shape of the game bridge.
 *
 * <p>There is deliberately no {@code .aidl} file in this project: the game runs in the {@code :game}
 * process and the launcher in the main one, so the launcher always talks to a {@code BinderProxy}.
 * {@link GameBridgeBinder} implements this interface with hand written
 * {@code Parcel} marshalling in {@code onTransact}, and {@link GameBridgeRemote} calls the very same
 * transaction codes from the client side. When both ends happen to live in the same process (the
 * activity has not been moved to {@code :game} yet) the plain interface methods are called directly.
 */
public interface IGameBridgeBinder extends GameBridge {

    /** Interface name written into every transaction parcel. */
    String DESCRIPTOR = "org.levimc.launcher.core.gamebridge.IGameBridgeBinder";

    /** Transaction: {@link GameBridge#isGameRunning()}. */
    int TX_IS_GAME_RUNNING = android.os.IBinder.FIRST_CALL_TRANSACTION;
    /** Transaction: {@link GameBridge#getGamePid()}. */
    int TX_GET_GAME_PID = android.os.IBinder.FIRST_CALL_TRANSACTION + 1;
    /** Transaction: {@link GameBridge#isBridgeAvailable()}. */
    int TX_IS_BRIDGE_AVAILABLE = android.os.IBinder.FIRST_CALL_TRANSACTION + 2;
    /** Transaction: {@link GameBridge#screenshot()}. */
    int TX_SCREENSHOT = android.os.IBinder.FIRST_CALL_TRANSACTION + 3;
    /** Transaction: {@link GameBridge#surfaceSize()}. */
    int TX_SURFACE_SIZE = android.os.IBinder.FIRST_CALL_TRANSACTION + 4;
    /** Transaction: {@link GameBridge#tap(int, int)}. */
    int TX_TAP = android.os.IBinder.FIRST_CALL_TRANSACTION + 5;
    /** Transaction: {@link GameBridge#swipe(int, int, int, int, int)}. */
    int TX_SWIPE = android.os.IBinder.FIRST_CALL_TRANSACTION + 6;
    /** Transaction: {@link GameBridge#longPress(int, int, int)}. */
    int TX_LONG_PRESS = android.os.IBinder.FIRST_CALL_TRANSACTION + 7;
    /** Transaction: {@link GameBridge#key(int)}. */
    int TX_KEY = android.os.IBinder.FIRST_CALL_TRANSACTION + 8;
    /** Transaction: {@link GameBridge#text(String)}. */
    int TX_TEXT = android.os.IBinder.FIRST_CALL_TRANSACTION + 9;
    /** Transaction: {@link GameBridge#gameLogTail(int)}. */
    int TX_GAME_LOG_TAIL = android.os.IBinder.FIRST_CALL_TRANSACTION + 10;
    /** Transaction: {@link GameBridge#elfSymbols(String, String, int)}. */
    int TX_ELF_SYMBOLS = android.os.IBinder.FIRST_CALL_TRANSACTION + 11;
    /** Transaction: {@link GameBridge#elfSymbolOffset(String, String)}. */
    int TX_ELF_SYMBOL_OFFSET = android.os.IBinder.FIRST_CALL_TRANSACTION + 12;
    /** Transaction: {@link GameBridge#elfScanSignature(String, String, int)}. */
    int TX_ELF_SCAN_SIGNATURE = android.os.IBinder.FIRST_CALL_TRANSACTION + 13;
    /** Transaction: {@link GameBridge#elfStrings(String, String, int)}. */
    int TX_ELF_STRINGS = android.os.IBinder.FIRST_CALL_TRANSACTION + 14;
    /** Transaction: {@link GameBridge#elfSegments(String)}. */
    int TX_ELF_SEGMENTS = android.os.IBinder.FIRST_CALL_TRANSACTION + 15;
}
