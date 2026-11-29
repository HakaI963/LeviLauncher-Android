package org.levimc.launcher.core.gamebridge;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Launcher side singleton that owns the connection to {@link GameBridgeService} in {@code :game}.
 *
 * <p>Wiring: {@code GameBridgeClient.get(context)} returns the singleton, which implements
 * {@link GameBridge}. The first call binds lazily with {@link Context#BIND_AUTO_CREATE}; a lost
 * connection is retried with exponential backoff (250 ms doubling up to 30 s). The binder is
 * watched with {@link IBinder#linkToDeath}, so a native crash inside {@code libminecraftpe.so}
 * reaches the launcher as {@link GameBridgeListener#onGameProcessDied()} instead of as a silent
 * timeout.
 *
 * <p>Every bridge method is a fast fail: with no live connection it returns the fast default
 * ({@code false}, {@code -1}, {@code null} or {@code ""}) immediately and never blocks waiting for a
 * game that may never appear. Calls that do reach the game are bounded on the game side, so a busy
 * game returns a default instead of hanging the caller; gestures are the only exception because
 * they take as long as the gesture itself.
 *
 * <p>The client also listens for the {@code GAME_STATE} broadcast and, when the binder dies without
 * a {@code FINISHED} announcement, emits {@code CRASHED} so every launcher component sees one
 * consistent story.
 */
public final class GameBridgeClient implements GameBridge {

    private static final String TAG = "GameBridgeClient";

    /** Action put on the bind intent; the service does not filter on it. */
    private static final String ACTION_BIND = "org.levimc.launcher.action.BIND_GAME_BRIDGE";
    /** First reconnect delay. */
    private static final long MIN_RETRY_MS = 250L;
    /** Reconnect delay cap. */
    private static final long MAX_RETRY_MS = 30000L;

    private static volatile GameBridgeClient instance;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private final CopyOnWriteArrayList<GameBridgeListener> listeners = new CopyOnWriteArrayList<>();

    private volatile GameBridge active;
    private volatile IBinder binder;
    private volatile boolean bound;
    private volatile boolean connecting;
    private volatile boolean finishedReceived;
    private volatile boolean deathReported;
    private volatile String lastState = "";
    private volatile int lastKnownPid = -1;

    private long nextRetryAt;
    private int attempt;
    private boolean receiverRegistered;

    private final IBinder.DeathRecipient deathRecipient = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            handleBinderDied();
        }
    };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            handleConnected(service);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            handleDisconnected();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            handleBinderDied();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            handleDisconnected();
        }
    };

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            handleGameState(intent);
        }
    };

    private GameBridgeClient(Context context) {
        Context application = context == null ? null : context.getApplicationContext();
        this.appContext = application != null ? application : context;
    }

    /**
     * Returns the launcher process singleton, binding to the game on first use.
     *
     * <p>The declared return type is the concrete client if you need
     * {@link #addListener(GameBridgeListener)}; assigning it to a {@link GameBridge} works because
     * the client implements that interface.
     *
     * @param context any context of the launcher process; the application context is kept
     * @return the singleton bridge, never {@code null}
     */
    public static GameBridgeClient get(Context context) {
        return client(context);
    }

    /**
     * Returns the singleton with its listener API.
     *
     * @param context any context of the launcher process
     * @return the singleton client, never {@code null}
     */
    public static GameBridgeClient client(Context context) {
        GameBridgeClient local = instance;
        if (local == null) {
            synchronized (GameBridgeClient.class) {
                local = instance;
                if (local == null) {
                    local = new GameBridgeClient(context);
                    instance = local;
                }
            }
        }
        local.ensureReady();
        return local;
    }

    /**
     * Subscribes to game lifecycle callbacks; every callback arrives on the main thread.
     *
     * @param listener listener to add, ignored when {@code null}
     */
    public void addListener(GameBridgeListener listener) {
        if (listener == null) {
            return;
        }
        listeners.addIfAbsent(listener);
        if (isBridgeAvailable()) {
            notifyOnMain(new ListenerCall() {
                @Override
                public void run(GameBridgeListener target) {
                    target.onBridgeConnected();
                }
            });
        }
    }

    /**
     * Unsubscribes a listener.
     *
     * @param listener listener to remove, ignored when {@code null}
     */
    public void removeListener(GameBridgeListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /** Last {@code GAME_STATE} value seen from the game process, or {@code ""}. */
    public String getLastGameState() {
        return lastState;
    }

    /** True when the game announced {@code FINISHED} or {@code STOPPED}, so a later death is not a crash. */
    public boolean isFinishedReceived() {
        return finishedReceived;
    }

    /** Last known game pid, or {@code -1}. */
    public int getLastKnownPid() {
        return lastKnownPid;
    }

    // ------------------------------------------------------------ connection

    /** Registers the state receiver and starts binding; safe to call repeatedly. */
    private void ensureReady() {
        registerStateReceiver();
        ensureBound();
    }

    /**
     * Binds to the game service unless a connection already exists and no retry is pending.
     *
     * <p>Binding a {@code android:process=":game"} service starts that process, so binding eagerly
     * would leave a permanent Minecraft process behind before the player ever presses Play, and
     * every "is the game running" check would answer yes. Only bind once the game runtime has
     * announced that it started.
     */
    private void ensureBound() {
        if (appContext == null) {
            return;
        }
        if (!org.levimc.launcher.core.minecraft.GameRuntimeState.isRunning()) {
            return;
        }
        synchronized (lock) {
            if (bound || connecting || active != null) {
                return;
            }
            if (SystemClock.elapsedRealtime() < nextRetryAt) {
                return;
            }
            connecting = true;
        }
        boolean started = false;
        try {
            Intent intent = new Intent(appContext, GameBridgeService.class);
            intent.setAction(ACTION_BIND);
            started = appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            Log.w(TAG, "bindService to the game process failed", t);
        }
        if (!started) {
            synchronized (lock) {
                connecting = false;
            }
            scheduleReconnect();
        }
    }

    /** Schedules the next bind attempt with exponential backoff. */
    private void scheduleReconnect() {
        final long delay;
        synchronized (lock) {
            delay = Math.min(MAX_RETRY_MS, MIN_RETRY_MS << Math.min(attempt, 7));
            attempt++;
            nextRetryAt = SystemClock.elapsedRealtime() + delay;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                ensureBound();
            }
        }, delay);
    }

    /** Wires the freshly connected binder into a bridge and announces it. */
    private void handleConnected(IBinder service) {
        GameBridge bridge = null;
        if (service != null) {
            if (service instanceof IGameBridgeBinder) {
                // Same process: the activity has not been moved to :game yet, call it directly.
                bridge = (IGameBridgeBinder) service;
            } else {
                bridge = new GameBridgeRemote(service);
            }
        }
        synchronized (lock) {
            connecting = false;
            if (service == null) {
                bound = false;
                active = null;
                binder = null;
            } else {
                bound = true;
                binder = service;
                active = bridge;
            }
            attempt = 0;
            nextRetryAt = 0L;
            deathReported = false;
        }
        if (service == null) {
            scheduleReconnect();
            return;
        }
        try {
            service.linkToDeath(deathRecipient, 0);
        } catch (RemoteException e) {
            Log.w(TAG, "linkToDeath failed, the game process is already gone", e);
        }
        notifyOnMain(new ListenerCall() {
            @Override
            public void run(GameBridgeListener target) {
                target.onBridgeConnected();
            }
        });
        probeGameState();
    }

    /** Handles a clean service disconnection (the component went away, not the process). */
    private void handleDisconnected() {
        IBinder previous;
        synchronized (lock) {
            previous = binder;
            binder = null;
            bound = false;
            connecting = false;
            active = null;
        }
        if (previous != null) {
            try {
                previous.unlinkToDeath(deathRecipient, 0);
            } catch (Throwable ignored) {
                // Already dead; nothing to unlink.
            }
        }
        notifyOnMain(new ListenerCall() {
            @Override
            public void run(GameBridgeListener target) {
                target.onBridgeDisconnected();
            }
        });
        scheduleReconnect();
    }

    /** Handles binder death, which is how a native crash inside the game reaches the launcher. */
    private void handleBinderDied() {
        if (deathReported) {
            // onBindingDied, the death recipient and a failed call can all report the same death.
            return;
        }
        deathReported = true;
        synchronized (lock) {
            binder = null;
            bound = false;
            connecting = false;
            active = null;
        }
        notifyOnMain(new ListenerCall() {
            @Override
            public void run(GameBridgeListener target) {
                target.onGameProcessDied();
            }
        });
        if (!finishedReceived) {
            lastState = GameProcessEvents.STATE_CRASHED;
            Log.w(TAG, "game process died without FINISHED, reporting CRASHED");
            GameStateBroadcaster.sendCrashed(appContext, "game bridge binder died");
        }
        scheduleReconnect();
    }

    /** Checks on a worker thread whether a game is already attached, then announces it. */
    private void probeGameState() {
        Thread probe = new Thread(new Runnable() {
            @Override
            public void run() {
                GameBridge bridge = active;
                if (bridge == null) {
                    return;
                }
                boolean running;
                try {
                    running = bridge.isGameRunning();
                    int pid = bridge.getGamePid();
                    if (pid > 0) {
                        lastKnownPid = pid;
                    }
                } catch (Throwable t) {
                    return;
                }
                if (running) {
                    finishedReceived = false;
                    notifyOnMain(new ListenerCall() {
                        @Override
                        public void run(GameBridgeListener target) {
                            target.onGameStarted();
                        }
                    });
                }
            }
        }, "gamebridge-probe");
        probe.setDaemon(true);
        probe.start();
    }

    /** Registers the game state receiver once. */
    private void registerStateReceiver() {
        if (appContext == null) {
            return;
        }
        synchronized (lock) {
            if (receiverRegistered) {
                return;
            }
            try {
                ContextCompat.registerReceiver(appContext, stateReceiver,
                        GameStateBroadcaster.filter(), ContextCompat.RECEIVER_NOT_EXPORTED);
                receiverRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "registerReceiver for game state failed", t);
            }
        }
    }

    /** Applies one {@code GAME_STATE} broadcast. */
    private void handleGameState(Intent intent) {
        if (intent == null) {
            return;
        }
        String state = intent.getStringExtra(GameProcessEvents.EXTRA_STATE);
        int pid = intent.getIntExtra(GameProcessEvents.EXTRA_PID, -1);
        if (state == null) {
            return;
        }
        lastState = state;
        if (pid > 0) {
            lastKnownPid = pid;
        }
        if (GameProcessEvents.STATE_FINISHED.equals(state)
                || GameProcessEvents.STATE_STOPPED.equals(state)) {
            finishedReceived = true;
            return;
        }
        if (GameProcessEvents.STATE_STARTED.equals(state)) {
            finishedReceived = false;
            deathReported = false;
            ensureBound();
            notifyOnMain(new ListenerCall() {
                @Override
                public void run(GameBridgeListener target) {
                    target.onGameStarted();
                }
            });
        }
    }

    // ----------------------------------------------------------------- calls

    /** Returns the live bridge, kicking a bind attempt when there is none. */
    private GameBridge delegate() {
        GameBridge bridge = active;
        if (bridge == null) {
            ensureBound();
        }
        return bridge;
    }

    /** Reports a failed call and converts dead object errors into binder death handling. */
    private void onFailure(Throwable failure) {
        if (failure instanceof android.os.DeadObjectException) {
            handleBinderDied();
            return;
        }
        if (failure instanceof RemoteException) {
            Log.w(TAG, "remote call failed", failure);
            return;
        }
        Log.w(TAG, "bridge call failed", failure);
    }

    /** True when a Minecraft activity is attached in the game process. */
    @Override
    public boolean isGameRunning() {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.isGameRunning();
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Pid of the game process, or {@code -1} without a connection. */
    @Override
    public int getGamePid() {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return lastKnownPid;
        }
        try {
            int pid = bridge.getGamePid();
            if (pid > 0) {
                lastKnownPid = pid;
            }
            return pid;
        } catch (Throwable t) {
            onFailure(t);
            return lastKnownPid;
        }
    }

    /** True when the binder to the game process is alive. */
    @Override
    public boolean isBridgeAvailable() {
        IBinder current = binder;
        if (current == null) {
            return false;
        }
        try {
            return current.isBinderAlive();
        } catch (Throwable t) {
            return false;
        }
    }

    /** Captures the game surface, or {@code null} without a connection. */
    @Override
    public Bitmap screenshot() {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return null;
        }
        try {
            return bridge.screenshot();
        } catch (Throwable t) {
            onFailure(t);
            return null;
        }
    }

    /** Size of the game surface as {@code [w, h]}, or {@code null}. */
    @Override
    public int[] surfaceSize() {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return null;
        }
        try {
            return bridge.surfaceSize();
        } catch (Throwable t) {
            onFailure(t);
            return null;
        }
    }

    /** Taps at {@code (x, y)}. */
    @Override
    public boolean tap(int x, int y) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.tap(x, y);
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Drags across the surface. */
    @Override
    public boolean swipe(int x1, int y1, int x2, int y2, int durationMs) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.swipe(x1, y1, x2, y2, durationMs);
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Holds a point down. */
    @Override
    public boolean longPress(int x, int y, int durationMs) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.longPress(x, y, durationMs);
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Sends one key down/up pair. */
    @Override
    public boolean key(int keyCode) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.key(keyCode);
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Types text into the game. */
    @Override
    public boolean text(String text) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return false;
        }
        try {
            return bridge.text(text);
        } catch (Throwable t) {
            onFailure(t);
            return false;
        }
    }

    /** Tail of the game logcat, or {@code ""} without a connection. */
    @Override
    public String gameLogTail(int maxLines) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.gameLogTail(maxLines);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    /** ELF symbol listing as JSON, or {@code ""} without a connection. */
    @Override
    public String elfSymbols(String libPath, String filter, int limit) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.elfSymbols(libPath, filter, limit);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    /** ELF symbol/address resolution as JSON, or {@code ""} without a connection. */
    @Override
    public String elfSymbolOffset(String libPath, String symbol) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.elfSymbolOffset(libPath, symbol);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    /** ELF wildcard signature scan as JSON, or {@code ""} without a connection. */
    @Override
    public String elfScanSignature(String libPath, String hexPattern, int maxHits) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.elfScanSignature(libPath, hexPattern, maxHits);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    /** ELF string listing as JSON, or {@code ""} without a connection. */
    @Override
    public String elfStrings(String libPath, String filter, int limit) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.elfStrings(libPath, filter, limit);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    /** ELF segment/section summary as JSON, or {@code ""} without a connection. */
    @Override
    public String elfSegments(String libPath) {
        GameBridge bridge = delegate();
        if (bridge == null) {
            return "";
        }
        try {
            String result = bridge.elfSegments(libPath);
            return result == null ? "" : result;
        } catch (Throwable t) {
            onFailure(t);
            return "";
        }
    }

    // --------------------------------------------------------------- listeners

    /** One listener callback, so the notify helpers stay tiny. */
    private interface ListenerCall {
        void run(GameBridgeListener target);
    }

    /** Delivers one callback to every listener on the main thread, isolating failures. */
    private void notifyOnMain(final ListenerCall call) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                for (GameBridgeListener listener : listeners) {
                    try {
                        call.run(listener);
                    } catch (Throwable t) {
                        Log.w(TAG, "listener threw", t);
                    }
                }
            }
        });
    }
}
