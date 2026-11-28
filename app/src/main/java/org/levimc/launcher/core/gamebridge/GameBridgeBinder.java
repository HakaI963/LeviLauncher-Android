package org.levimc.launcher.core.gamebridge;

import android.graphics.Bitmap;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * Server side binder returned by {@link GameBridgeService#onBind} inside the game process.
 *
 * <p>Every method simply forwards to {@link GameDeviceBridge}. Because the launcher lives in another
 * process it never sees this object directly but a {@code BinderProxy}, so {@link #onTransact}
 * implements the whole wire protocol by hand — that is the reason this project needs no
 * {@code .aidl} file. {@link GameBridgeRemote} is the matching client side; both sides must agree on
 * the order of the values written per transaction code.
 *
 * <p>Transactions are synchronous: the caller gets a real result instead of a fire-and-forget
 * message, and a failing bridge never throws across the binder boundary — it writes nothing, which
 * the client reads back as the fast default.
 */
public final class GameBridgeBinder extends Binder implements IGameBridgeBinder {

    private static final String TAG = "GameBridgeBinder";
    private static final GameBridgeBinder INSTANCE = new GameBridgeBinder();

    private GameBridgeBinder() {
    }

    /** Returns the process wide binder instance handed out by the service. */
    public static GameBridgeBinder get() {
        return INSTANCE;
    }

    /** The device bridge this binder forwards to. */
    private static GameBridge target() {
        return GameDeviceBridge.get();
    }

    /** True when Minecraft is attached to the game process. */
    @Override
    public boolean isGameRunning() {
        return target().isGameRunning();
    }

    /** Pid of the game process, or {@code -1}. */
    @Override
    public int getGamePid() {
        return target().getGamePid();
    }

    /** True when the game process can answer requests. */
    @Override
    public boolean isBridgeAvailable() {
        return target().isBridgeAvailable();
    }

    /** Captures the game surface. */
    @Override
    public Bitmap screenshot() {
        return target().screenshot();
    }

    /** Size of the game surface as {@code [w, h]}. */
    @Override
    public int[] surfaceSize() {
        return target().surfaceSize();
    }

    /** Taps at {@code (x, y)}. */
    @Override
    public boolean tap(int x, int y) {
        return target().tap(x, y);
    }

    /** Drags across the surface. */
    @Override
    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        return target().swipe(x1, y1, x2, y2, durationMs);
    }

    /** Holds a point down. */
    @Override
    public boolean longPress(int x, int y, int durationMs) {
        return target().longPress(x, y, durationMs);
    }

    /** Sends one key down/up pair. */
    @Override
    public boolean key(int keyCode) {
        return target().key(keyCode);
    }

    /** Types text into the game. */
    @Override
    public boolean text(String text) {
        return target().text(text);
    }

    /** Tail of the game logcat. */
    @Override
    public String gameLogTail(int maxLines) {
        return target().gameLogTail(maxLines);
    }

    /** ELF symbol listing. */
    @Override
    public String elfSymbols(String libPath, String filter, int limit) {
        return target().elfSymbols(libPath, filter, limit);
    }

    /** ELF symbol/address resolution. */
    @Override
    public String elfSymbolOffset(String libPath, String symbol) {
        return target().elfSymbolOffset(libPath, symbol);
    }

    /** ELF wildcard signature scan. */
    @Override
    public String elfScanSignature(String libPath, String hexPattern, int maxHits) {
        return target().elfScanSignature(libPath, hexPattern, maxHits);
    }

    /** ELF string listing. */
    @Override
    public String elfStrings(String libPath, String filter, int limit) {
        return target().elfStrings(libPath, filter, limit);
    }

    /** ELF segment/section summary. */
    @Override
    public String elfSegments(String libPath) {
        return target().elfSegments(libPath);
    }

    /**
     * Hand written marshalling for every transaction; mirrors {@link GameBridgeRemote}.
     *
     * <p>A failure inside the bridge is swallowed and an empty reply is returned, which the client
     * interprets as the fast default for that call.
     */
    @Override
    @SuppressWarnings("deprecation")
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == IBinder.INTERFACE_TRANSACTION) {
            reply.writeString(DESCRIPTOR);
            return true;
        }
        if (code < TX_IS_GAME_RUNNING || code > TX_ELF_SEGMENTS) {
            return super.onTransact(code, data, reply, flags);
        }
        try {
            data.enforceInterface(DESCRIPTOR);
            switch (code) {
                case TX_IS_GAME_RUNNING:
                    reply.writeInt(isGameRunning() ? 1 : 0);
                    return true;
                case TX_GET_GAME_PID:
                    reply.writeInt(getGamePid());
                    return true;
                case TX_IS_BRIDGE_AVAILABLE:
                    reply.writeInt(isBridgeAvailable() ? 1 : 0);
                    return true;
                case TX_SCREENSHOT: {
                    Bitmap bitmap = screenshot();
                    reply.writeInt(bitmap == null ? 0 : 1);
                    if (bitmap != null) {
                        reply.writeParcelable(bitmap, 0);
                    }
                    return true;
                }
                case TX_SURFACE_SIZE: {
                    int[] size = surfaceSize();
                    reply.writeInt(size == null ? 0 : 1);
                    if (size != null) {
                        reply.writeIntArray(size);
                    }
                    return true;
                }
                case TX_TAP:
                    reply.writeInt(tap(data.readInt(), data.readInt()) ? 1 : 0);
                    return true;
                case TX_SWIPE:
                    reply.writeInt(swipe(data.readInt(), data.readInt(), data.readInt(),
                            data.readInt(), data.readInt()) ? 1 : 0);
                    return true;
                case TX_LONG_PRESS:
                    reply.writeInt(longPress(data.readInt(), data.readInt(), data.readInt()) ? 1 : 0);
                    return true;
                case TX_KEY:
                    reply.writeInt(key(data.readInt()) ? 1 : 0);
                    return true;
                case TX_TEXT:
                    reply.writeInt(text(data.readString()) ? 1 : 0);
                    return true;
                case TX_GAME_LOG_TAIL:
                    reply.writeString(gameLogTail(data.readInt()));
                    return true;
                case TX_ELF_SYMBOLS:
                    reply.writeString(elfSymbols(data.readString(), data.readString(), data.readInt()));
                    return true;
                case TX_ELF_SYMBOL_OFFSET:
                    reply.writeString(elfSymbolOffset(data.readString(), data.readString()));
                    return true;
                case TX_ELF_SCAN_SIGNATURE:
                    reply.writeString(elfScanSignature(data.readString(), data.readString(), data.readInt()));
                    return true;
                case TX_ELF_STRINGS:
                    reply.writeString(elfStrings(data.readString(), data.readString(), data.readInt()));
                    return true;
                case TX_ELF_SEGMENTS:
                    reply.writeString(elfSegments(data.readString()));
                    return true;
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        } catch (Throwable t) {
            Log.w(TAG, "transaction " + code + " failed", t);
            return true;
        }
    }
}
