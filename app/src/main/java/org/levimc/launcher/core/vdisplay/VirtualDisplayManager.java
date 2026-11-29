/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;
import android.view.View;

import org.json.JSONObject;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main-process entry point of the virtual display ("virtual screen") feature.
 *
 * <p>Ported from android-virtual-screen's session manager, reduced to what LeviLauncher needs:
 * one virtual display that hosts Minecraft in the existing activity classes, presented as a small
 * window inside the launcher or as a floating window, while the launcher stays alive.
 *
 * <p>The display is created by the app itself on a {@code SurfaceView} the launcher owns, so the
 * feature works without root. The privileged helper process ported from the reference project is
 * only a secondary path for ROMs where the in-process display is refused.
 *
 * <p>Every public method is safe to call from the UI thread and never throws; failures are kept in
 * {@link #status()} and surfaced by {@link #getLastError()}.
 */
public final class VirtualDisplayManager {

    private static final String TAG = "VDisplayManager";

    /** Presentation of the hosted game. */
    public enum Mode {
        /** Virtual display off: Minecraft plays in its normal fullscreen activity. */
        OFF,
        /** Virtual display presented full screen over the launcher. */
        FULLSCREEN,
        /** Virtual display presented as a small window inside the launcher. */
        WINDOW,
        /** Virtual display presented as a draggable floating window over other apps. */
        FLOATING;

        boolean isRunning() {
            return this != OFF;
        }

        static Mode fromName(String value, Mode fallback) {
            if (value == null) return fallback;
            for (Mode mode : values()) {
                if (mode.name().equals(value)) return mode;
            }
            return fallback;
        }
    }

    /** Receives engine state changes and frames on an arbitrary thread. */
    public interface Listener {
        void onVDisplayStateChanged();

        void onVDisplayFrame(Bitmap frame);
    }

    private static final String PREFS = "vdisplay_settings";
    private static final String KEY_MODE = "mode";
    private static final int MAX_WIDTH = 1920;
    private static final int MAX_HEIGHT = 1080;
    private static final int MIN_WIDTH = 640;
    private static final int MIN_HEIGHT = 360;

    private static volatile VirtualDisplayManager instance;

    private final Context context;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "vdisplay-manager");
        thread.setDaemon(true);
        return thread;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean startQueued = new AtomicBoolean(false);
    private final VDisplayEngine engine;

    private volatile Mode mode;
    private volatile String lastError;
    private volatile boolean gameRequested;
    private volatile Activity host;

    private VirtualDisplayManager(Context source) {
        context = source.getApplicationContext() != null ? source.getApplicationContext() : source;
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        mode = Mode.fromName(preferences.getString(KEY_MODE, null), Mode.OFF);
        engine = new VDisplayEngine(context, new VDisplayEngine.Callback() {
            @Override
            public void onEngineStateChanged() {
                notifyState();
            }

            @Override
            public void onEngineFrame(Bitmap frame) {
                notifyFrame(frame);
            }

            @Override
            public void onEngineError(String code) {
                lastError = code;
                notifyState();
            }
        });
    }

    /** Process-wide instance bound to the application context. */
    public static VirtualDisplayManager get(Context c) {
        VirtualDisplayManager local = instance;
        if (local == null) {
            synchronized (VirtualDisplayManager.class) {
                local = instance;
                if (local == null) {
                    local = new VirtualDisplayManager(c);
                    instance = local;
                }
            }
        }
        return local;
    }

    // ------------------------------------------------------------------ capability

    /**
     * True when this device can host a virtual display at all (Android 10+). The app-created
     * display needs no root; {@link #isPrivileged()} reports which backend is actually active.
     */
    public boolean isSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    }

    /** True when the privileged helper process is the active backend. */
    public boolean isPrivileged() {
        return engine.isPrivileged();
    }

    /** True when a {@code su} binary exists, so the privileged path may be attempted. */
    public boolean isRootAvailable() {
        return RootShell.rootLikely();
    }

    /** Runs the real {@code su -c id -u} probe in the background. */
    public void probeRootAsync() {
        worker.execute(() -> {
            try {
                if (!RootShell.probeRoot()) lastError = "ROOT_PERMISSION_DENIED";
            } catch (Throwable failure) {
                lastError = code(failure);
            } finally {
                notifyState();
            }
        });
    }

    // ------------------------------------------------------------------ state

    public boolean isRunning() {
        return engine.isRunning();
    }

    /** Persisted presentation mode. */
    /** Fullscreen and floating presentations are retired: they collapse into the small window. */
    public static Mode normalize(Mode mode) {
        if (mode == Mode.FULLSCREEN || mode == Mode.FLOATING) return Mode.WINDOW;
        return mode;
    }

    public Mode getMode() {
        return mode;
    }

    /**
     * Applies and persists a mode: {@link Mode#OFF} stops the engine, everything else starts it.
     * Starting is asynchronous so the UI thread is never blocked; poll {@link #status()}.
     */
    public boolean setMode(Mode m) {
        try {
            Mode next = m == null ? Mode.OFF : m;
            mode = next;
            try {
                preferences.edit().putString(KEY_MODE, next.name()).apply();
            } catch (Throwable ignored) {
                // Persisting is best effort; the in-memory mode still applies.
            }
            if (!next.isRunning()) {
                if (host != null) VDisplayWindow.detachOverlay(this, host);
                // A hosted game cannot outlive its display: stop it first, on the same worker the
                // engine stop is queued on, so the order stays deterministic.
                if (gameRequested) {
                    gameRequested = false;
                    try {
                        worker.execute(() -> {
                            try {
                                VDisplayGameHost.finishHostedGame(context, engine.isPrivileged());
                            } catch (Throwable ignored) {
                                // The game process is already gone.
                            }
                        });
                    } catch (Throwable ignored) {
                        // Nothing else to do.
                    }
                }
                worker.execute(this::stopEngineQuietly);
                notifyState();
                return true;
            }
            lastError = null;
            ensureForegroundService();
            if (!engine.isRunning()) requestStart();
            if (host != null) applyPresentation();
            notifyState();
            return true;
        } catch (Throwable failure) {
            lastError = code(failure);
            Log.w(TAG, "setMode failed", failure);
            notifyState();
            return false;
        }
    }

    public int getDisplayId() {
        return engine.getDisplayId();
    }

    public String getLastError() {
        return lastError;
    }

    // ------------------------------------------------------------------ game display

    /**
     * Creates (if needed) the display that will host Minecraft and makes sure a window host
     * exists. Returns the display id to pass to {@code ActivityOptions.setLaunchDisplayId}, or 0
     * when the game should be launched normally on the default display.
     *
     * <p>The virtual display is created without an output surface and receives the window surface
     * as soon as the small window is laid out, so this method never waits for a layout pass.
     */
    public int prepareGameDisplay() {
        try {
            Mode current = mode;
            if (current == Mode.OFF) return 0;
            int existing = engine.getDisplayId();
            if (existing > 0) {
                gameRequested = true;
                ensureForegroundService();
                return existing;
            }
            if (!isSupported()) {
                lastError = "ANDROID_VERSION_UNSUPPORTED";
                notifyState();
                return 0;
            }
            int[] size = displaySize();
            int displayId = -1;
            // Reference architecture: with root, the privileged display owns the display and streams
            // frames to us. It is the only backend whose content we can mirror on every ROM, so it
            // goes first; the in-process display stays as the fallback for unrooted devices.
            if (RootShell.probeRoot() && engine.startPrivileged(size[0], size[1], density())) {
                displayId = engine.getDisplayId();
            }
            if (displayId <= 0) {
                if (!VDisplayWindow.ensureHost(this, host)) {
                    lastError = VDisplayWindow.hostUnavailableReason();
                    notifyState();
                    return 0;
                }
                Surface surface = VDisplayWindow.hostSurface();
                displayId = engine.prepare(size[0], size[1], density(), surface);
            }
            if (displayId > 0) {
                gameRequested = true;
                lastError = null;
                ensureForegroundService();
            } else {
                lastError = engine.getLastError() != null ? engine.getLastError() : "DISPLAY_CREATE_FAILED";
            }
            notifyState();
            return displayId;
        } catch (Throwable failure) {
            lastError = code(failure);
            Log.w(TAG, "prepareGameDisplay failed", failure);
            notifyState();
            return 0;
        }
    }

    /** Display id currently hosting the game, or 0. */
    public int getGameDisplayId() {
        return engine.getDisplayId();
    }

    /** Closes the game display and stops the keep-alive service. */
    public void releaseGameDisplay() {
        gameRequested = false;
        try {
            worker.execute(() -> {
                stopEngineQuietly();
                VDisplayKeepAliveService.stop(context);
            });
        } catch (Throwable ignored) {
            // Nothing else to release.
        }
        notifyState();
    }

    /**
     * Launches the existing Minecraft entry classes onto the virtual display.
     * Returns false when no display could be obtained.
     */
    public boolean startHostedGame() {
        try {
            if (!mode.isRunning()) setMode(Mode.WINDOW);
            int displayId = prepareGameDisplay();
            if (displayId <= 0) {
                if (lastError == null) lastError = "NO_VIRTUAL_DISPLAY";
                notifyState();
                return false;
            }
            String error = VDisplayGameHost.launchOnDisplay(context, host, displayId);
            if (error != null) {
                lastError = error;
                notifyState();
                return false;
            }
            gameRequested = true;
            lastError = null;
            notifyState();
            return true;
        } catch (Throwable failure) {
            lastError = code(failure);
            Log.w(TAG, "startHostedGame failed", failure);
            notifyState();
            return false;
        }
    }

    /** Stops the hosted game without closing the virtual display. */
    public void stopGame() {
        gameRequested = false;
        try {
            worker.execute(() -> {
                try {
                    VDisplayGameHost.finishHostedGame(context, engine.isPrivileged());
                } catch (Throwable failure) {
                    lastError = code(failure);
                    notifyState();
                }
            });
        } catch (Throwable ignored) {
            // A failed stop must not break the caller.
        }
    }

    /** True once a hosted launch was requested and not stopped. */
    public boolean isGameHosted() {
        return gameRequested;
    }

    // ------------------------------------------------------------------ geometry

    /** Moves the floating window to a screen position in pixels. */
    public boolean move(int x, int y) {
        try {
            return VDisplayWindow.move(this, host, x, y);
        } catch (Throwable failure) {
            lastError = code(failure);
            return false;
        }
    }

    /** Resizes the virtual display (and the small window) in pixels. */
    public boolean resize(int w, int h) {
        try {
            if (w <= 0 || h <= 0) {
                lastError = "INVALID_SIZE";
                return false;
            }
            boolean accepted = engine.resize(clamp(w, MIN_WIDTH, MAX_WIDTH), clamp(h, MIN_HEIGHT, MAX_HEIGHT));
            if (!accepted) lastError = "RESIZE_UNAVAILABLE";
            notifyState();
            return accepted;
        } catch (Throwable failure) {
            lastError = code(failure);
            return false;
        }
    }

    /** Latest frame of the hosted display, or null when idle. */
    public Bitmap capture() {
        try {
            return engine.capture();
        } catch (Throwable failure) {
            lastError = code(failure);
            return null;
        }
    }

    public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", lastError == null);
            out.put("mode", mode.name());
            out.put("running", engine.isRunning());
            out.put("displayId", engine.getDisplayId());
            out.put("width", engine.getWidth());
            out.put("height", engine.getHeight());
            out.put("rootAvailable", RootShell.rootLikely());
            out.put("error", lastError == null ? JSONObject.NULL : lastError);
            out.put("privileged", engine.isPrivileged());
            out.put("mirror", engine.getMirrorKind());
            out.put("gameRequested", gameRequested);
            out.put("overlayAttached", VDisplayWindow.isOverlayAttached());
            out.put("windowAttached", VDisplayWindow.isViewAttached());
        } catch (Throwable ignored) {
            out = new JSONObject();
        }
        return out;
    }

    // ------------------------------------------------------------------ window / overlay

    /**
     * Builds the in-app small-window container for {@link Mode#WINDOW}.
     * The returned view is already registered with this manager.
     */
    public View createWindowView(Activity activity) {
        return VDisplayWindow.createView(this, activity);
    }

    /** Shows the floating (or full screen) overlay over other apps. */
    public void attachOverlay(Activity activity) {
        try {
            if (activity != null) host = activity;
            VDisplayWindow.attachOverlay(this, activity != null ? activity : host);
            notifyState();
        } catch (Throwable failure) {
            lastError = code(failure);
            notifyState();
        }
    }

    public void detachOverlay() {
        try {
            VDisplayWindow.detachOverlay(this, host);
            notifyState();
        } catch (Throwable ignored) {
            // Detaching a window that does not exist is not an error.
        }
    }

    /** True when the floating window may be shown (permission granted). */
    public boolean canDrawOverlays() {
        return VDisplayWindow.canDrawOverlays(context);
    }

    // ------------------------------------------------------------------ host activity

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    VDisplayEngine engine() {
        return engine;
    }

    Context context() {
        return context;
    }

    /** Keeps the Activity used to launch the game and to host the overlay. */
    public void attachHost(Activity activity) {
        host = activity;
        if (activity != null && mode.isRunning()) applyPresentation();
    }

    public void detachHost(Activity activity) {
        if (host == activity) {
            VDisplayWindow.detachOverlay(this, host);
            host = null;
        }
    }

    /** Applies the current mode to the window layer (called when a host Activity appears). */
    void applyPresentation() {
        Activity activity = host;
        if (activity == null) return;
        try {
            switch (mode) {
                case FLOATING:
                case FULLSCREEN:
                    VDisplayWindow.attachOverlay(this, activity);
                    break;
                case WINDOW:
                case OFF:
                default:
                    VDisplayWindow.detachOverlay(this, activity);
                    break;
            }
        } catch (Throwable failure) {
            lastError = code(failure);
        }
    }

    // ------------------------------------------------------------------ internals

    private void requestStart() {
        if (!startQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                int[] size = displaySize();
                engine.start(size[0], size[1], density());
                if (engine.getDisplayId() <= 0) {
                    lastError = engine.getLastError() != null ? engine.getLastError() : "DISPLAY_CREATE_FAILED";
                } else {
                    lastError = null;
                }
            } catch (Throwable failure) {
                lastError = code(failure);
                Log.w(TAG, "engine start failed", failure);
            } finally {
                startQueued.set(false);
                notifyState();
            }
        });
    }

    private void stopEngineQuietly() {
        try {
            engine.stop();
            gameRequested = false;
        } catch (Throwable failure) {
            lastError = code(failure);
        } finally {
            notifyState();
        }
    }

    private void ensureForegroundService() {
        try {
            Intent intent = new Intent(context, VDisplayKeepAliveService.class);
            intent.setAction(VDisplayKeepAliveService.ACTION_ENSURE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Throwable failure) {
            // Background start restrictions: the display keeps working while the app is visible.
            Log.w(TAG, "keep-alive service start refused", failure);
            lastError = "KEEP_ALIVE_SERVICE_UNAVAILABLE";
        }
    }

    /** Display resolution: landscape, at most 1920x1080, never below the configured minimum. */
    private int[] displaySize() {
        int width = preferences.getInt("width", 0);
        int height = preferences.getInt("height", 0);
        if (width > 0 && height > 0) {
            return new int[]{clamp(width, MIN_WIDTH, MAX_WIDTH), clamp(height, MIN_HEIGHT, MAX_HEIGHT)};
        }
        int screenWidth = 1280;
        int screenHeight = 720;
        try {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            int shortSide = Math.min(metrics.widthPixels, metrics.heightPixels);
            int longSide = Math.max(metrics.widthPixels, metrics.heightPixels);
            if (shortSide > 0 && longSide > 0) {
                screenWidth = longSide;
                screenHeight = shortSide;
            }
        } catch (Throwable ignored) {
            // Fall back to 1280x720.
        }
        return new int[]{clamp(screenWidth, MIN_WIDTH, MAX_WIDTH), clamp(screenHeight, MIN_HEIGHT, MAX_HEIGHT)};
    }

    private int density() {
        int stored = preferences.getInt("density", 0);
        if (stored > 0) return stored;
        try {
            return context.getResources().getDisplayMetrics().densityDpi;
        } catch (Throwable failure) {
            return DisplayMetrics.DENSITY_DEFAULT * 2;
        }
    }

    private void notifyState() {
        for (Listener listener : listeners) {
            try {
                listener.onVDisplayStateChanged();
            } catch (Throwable ignored) {
                // A broken listener must not break the engine.
            }
        }
    }

    private void notifyFrame(Bitmap frame) {
        for (Listener listener : listeners) {
            try {
                listener.onVDisplayFrame(frame);
            } catch (Throwable ignored) {
                // Same as above.
            }
        }
    }

    static String code(Throwable failure) {
        if (failure == null) return "VIRTUAL_DISPLAY_FAILED";
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String message = cause.getMessage();
        if (message != null && message.matches("[A-Z0-9_]+")) return message;
        return cause instanceof UnsupportedOperationException ? "UNSUPPORTED" : "VIRTUAL_DISPLAY_FAILED";
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
