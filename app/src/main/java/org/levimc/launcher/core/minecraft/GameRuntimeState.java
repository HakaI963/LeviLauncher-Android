package org.levimc.launcher.core.minecraft;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import androidx.core.content.ContextCompat;

import org.levimc.launcher.core.gamebridge.GameProcessEvents;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Launcher-side view of the {@code :game} process.
 *
 * <p>Minecraft used to run inside the launcher process, so any game state could be read straight
 * from a static field — and a game crash killed the launcher. The game now lives in its own
 * process, which means:
 *
 * <ul>
 *   <li>a crash can only kill {@code :game}; the launcher keeps running and is still on the back
 *       stack, so the user lands back on the launcher home screen;</li>
 *   <li>everything the launcher UI wants to know about the game has to arrive as an event.</li>
 * </ul>
 *
 * <p>This class keeps that state in the launcher process. It is fed by two independent signals so
 * it also notices a hard kill that never got the chance to broadcast anything: the
 * {@link GameProcessEvents#ACTION_GAME_STATE} broadcast and a cheap liveness probe of
 * {@code /proc/<pid>}. Only call {@link #install(Context)} from the launcher process.
 */
public final class GameRuntimeState {

    /** Notified in the launcher process whenever the game starts, stops or dies. */
    public interface Listener {
        void onGameStateChanged(String state, int pid, String detail);
    }

    private static final long POLL_INTERVAL_MS = 1500L;

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static volatile boolean installed;
    private static volatile boolean running;
    private static volatile boolean crashed;
    private static volatile int gamePid = -1;
    private static volatile String lastDetail;
    private static volatile String lastState = GameProcessEvents.STATE_STOPPED;
    private static volatile long lastStateMillis;
    private static volatile String instanceId;

    private static android.os.Handler handler;
    private static final Runnable probe = new Runnable() {
        @Override
        public void run() {
            try {
                probeLiveness();
            } catch (Throwable ignored) {
            }
            android.os.Handler h = handler;
            if (h != null) {
                h.postDelayed(this, POLL_INTERVAL_MS);
            }
        }
    };

    private GameRuntimeState() {
    }

    /** Registers the receiver and the liveness probe. Call once from the launcher process. */
    public static void install(Context context) {
        if (installed) {
            return;
        }
        synchronized (GameRuntimeState.class) {
            if (installed) {
                return;
            }
            Context app = context.getApplicationContext();
            try {
                ContextCompat.registerReceiver(app, new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context ctx, Intent intent) {
                        if (intent == null || !GameProcessEvents.ACTION_GAME_STATE.equals(intent.getAction())) {
                            return;
                        }
                        applyState(
                                intent.getStringExtra(GameProcessEvents.EXTRA_STATE),
                                intent.getIntExtra(GameProcessEvents.EXTRA_PID, -1),
                                intent.getStringExtra(GameProcessEvents.EXTRA_DETAIL));
                    }
                }, GameProcessEvents.filter(), ContextCompat.RECEIVER_NOT_EXPORTED);
            } catch (Throwable ignored) {
            }
            handler = new android.os.Handler(android.os.Looper.getMainLooper());
            handler.postDelayed(probe, POLL_INTERVAL_MS);
            installed = true;
        }
    }

    /**
     * Applies a state event. A {@code STARTED} event for a new pid is what the launcher needs to
     * know before it starts polling; everything else is informational.
     */
    public static void applyState(String state, int pid, String detail) {
        if (state == null) {
            return;
        }
        boolean wasRunning = running;
        switch (state) {
            case GameProcessEvents.STATE_STARTED:
                running = true;
                crashed = false;
                break;
            case GameProcessEvents.STATE_FINISHED:
            case GameProcessEvents.STATE_STOPPED:
                running = false;
                crashed = false;
                break;
            case GameProcessEvents.STATE_CRASHED:
                running = false;
                crashed = true;
                break;
            case GameProcessEvents.STATE_LAUNCH_FAILED:
                running = false;
                crashed = true;
                break;
            default:
                return;
        }
        if (pid > 0) {
            gamePid = pid;
        }
        lastDetail = detail;
        lastState = state;
        lastStateMillis = System.currentTimeMillis();
        if (wasRunning != running || GameProcessEvents.STATE_CRASHED.equals(state)
                || GameProcessEvents.STATE_LAUNCH_FAILED.equals(state)) {
            notifyListeners(state, gamePid, detail);
        }
    }

    /**
     * The game never sent a goodbye if it was killed by the kernel, by OOM or by a native abort
     * that took the process down instantly. Watching the pid covers those cases.
     */
    private static void probeLiveness() {
        if (!running || gamePid <= 0) {
            return;
        }
        File proc = new File("/proc/" + gamePid);
        if (proc.exists()) {
            return;
        }
        // The process vanished without announcing anything: treat it as a crash.
        running = false;
        crashed = true;
        lastState = GameProcessEvents.STATE_CRASHED;
        lastStateMillis = System.currentTimeMillis();
        notifyListeners(GameProcessEvents.STATE_CRASHED, gamePid, "process exited without a broadcast");
    }

    private static void notifyListeners(String state, int pid, String detail) {
        for (Listener listener : listeners) {
            try {
                listener.onGameStateChanged(state, pid, detail);
            } catch (Throwable ignored) {
            }
        }
    }

    public static void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public static void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** True while a Minecraft process is alive. Consults {@code /proc} so a silent kill is caught. */
    public static boolean isRunning() {
        if (!running) {
            return false;
        }
        if (gamePid > 0 && !new File("/proc/" + gamePid).exists()) {
            return false;
        }
        return true;
    }

    public static boolean isCrashed() {
        return crashed;
    }

    public static int getGamePid() {
        return gamePid;
    }

    public static String getLastState() {
        return lastState;
    }

    public static String getLastDetail() {
        return lastDetail;
    }

    public static long getLastStateMillis() {
        return lastStateMillis;
    }

    public static void setInstanceId(String id) {
        instanceId = id;
    }

    public static String getInstanceId() {
        return instanceId;
    }

    /** Forgets a crash after the user acknowledged it, so the home screen stops nagging. */
    public static void clearCrash() {
        crashed = false;
        lastDetail = null;
    }
}
