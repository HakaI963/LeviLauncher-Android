package org.levimc.launcher.core.gamebridge;

import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

/**
 * Client side proxy that carries every {@link GameBridge} call to the game process.
 *
 * <p>{@link GameBridgeClient} creates one of these when the binder it receives is a real
 * {@code BinderProxy}. The transaction codes and the per-call payload order match
 * {@link GameBridgeBinder#onTransact} exactly; both sides are plain Java, no {@code .aidl} exists.
 *
 * <p>No method throws: a dead binder, a malformed reply or a timeout on the far side all collapse
 * into the fast default ({@code false}, {@code -1}, {@code null} or {@code ""}).
 */
final class GameBridgeRemote implements GameBridge {

    private static final String TAG = "GameBridgeRemote";

    private final IBinder binder;

    GameBridgeRemote(IBinder binder) {
        this.binder = binder;
    }

    /** The binder this proxy talks to. */
    IBinder getBinder() {
        return binder;
    }

    /** True while the remote object is still alive. */
    boolean isAlive() {
        try {
            return binder != null && binder.isBinderAlive() && binder.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when the game process has a live Minecraft activity. */
    @Override
    public boolean isGameRunning() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            if (!binder.transact(IGameBridgeBinder.TX_IS_GAME_RUNNING, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Pid of the game process, or {@code -1}. */
    @Override
    public int getGamePid() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            if (!binder.transact(IGameBridgeBinder.TX_GET_GAME_PID, data, reply, 0)) {
                return -1;
            }
            return reply.readInt();
        } catch (Throwable t) {
            return -1;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** True when the game process answers. */
    @Override
    public boolean isBridgeAvailable() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            if (!binder.transact(IGameBridgeBinder.TX_IS_BRIDGE_AVAILABLE, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Captures the game surface, or {@code null}. */
    @Override
    @SuppressWarnings("deprecation")
    public Bitmap screenshot() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            if (!binder.transact(IGameBridgeBinder.TX_SCREENSHOT, data, reply, 0)) {
                return null;
            }
            if (reply.readInt() == 0) {
                return null;
            }
            return reply.readParcelable(Bitmap.class.getClassLoader());
        } catch (Throwable t) {
            Log.w(TAG, "screenshot failed", t);
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Size of the game surface as {@code [w, h]}, or {@code null}. */
    @Override
    public int[] surfaceSize() {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            if (!binder.transact(IGameBridgeBinder.TX_SURFACE_SIZE, data, reply, 0)) {
                return null;
            }
            if (reply.readInt() == 0) {
                return null;
            }
            return reply.createIntArray();
        } catch (Throwable t) {
            return null;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Taps at {@code (x, y)}. */
    @Override
    public boolean tap(int x, int y) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeInt(x);
            data.writeInt(y);
            if (!binder.transact(IGameBridgeBinder.TX_TAP, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Drags across the surface. */
    @Override
    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeInt(x1);
            data.writeInt(y1);
            data.writeInt(x2);
            data.writeInt(y2);
            data.writeInt(durationMs);
            if (!binder.transact(IGameBridgeBinder.TX_SWIPE, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Holds a point down. */
    @Override
    public boolean longPress(int x, int y, int durationMs) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeInt(x);
            data.writeInt(y);
            data.writeInt(durationMs);
            if (!binder.transact(IGameBridgeBinder.TX_LONG_PRESS, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Sends one key down/up pair. */
    @Override
    public boolean key(int keyCode) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeInt(keyCode);
            if (!binder.transact(IGameBridgeBinder.TX_KEY, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Types text into the game. */
    @Override
    public boolean text(String text) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(text);
            if (!binder.transact(IGameBridgeBinder.TX_TEXT, data, reply, 0)) {
                return false;
            }
            return reply.readInt() != 0;
        } catch (Throwable t) {
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** Tail of the game logcat. */
    @Override
    public String gameLogTail(int maxLines) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeInt(maxLines);
            if (!binder.transact(IGameBridgeBinder.TX_GAME_LOG_TAIL, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** ELF symbol listing as JSON. */
    @Override
    public String elfSymbols(String libPath, String filter, int limit) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(libPath);
            data.writeString(filter);
            data.writeInt(limit);
            if (!binder.transact(IGameBridgeBinder.TX_ELF_SYMBOLS, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** ELF symbol/address resolution as JSON. */
    @Override
    public String elfSymbolOffset(String libPath, String symbol) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(libPath);
            data.writeString(symbol);
            if (!binder.transact(IGameBridgeBinder.TX_ELF_SYMBOL_OFFSET, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** ELF wildcard signature scan as JSON. */
    @Override
    public String elfScanSignature(String libPath, String hexPattern, int maxHits) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(libPath);
            data.writeString(hexPattern);
            data.writeInt(maxHits);
            if (!binder.transact(IGameBridgeBinder.TX_ELF_SCAN_SIGNATURE, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** ELF string listing as JSON. */
    @Override
    public String elfStrings(String libPath, String filter, int limit) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(libPath);
            data.writeString(filter);
            data.writeInt(limit);
            if (!binder.transact(IGameBridgeBinder.TX_ELF_STRINGS, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** ELF segment/section summary as JSON. */
    @Override
    public String elfSegments(String libPath) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IGameBridgeBinder.DESCRIPTOR);
            data.writeString(libPath);
            if (!binder.transact(IGameBridgeBinder.TX_ELF_SEGMENTS, data, reply, 0)) {
                return "";
            }
            String result = reply.readString();
            return result == null ? "" : result;
        } catch (Throwable t) {
            return "";
        } finally {
            reply.recycle();
            data.recycle();
        }
    }
}
