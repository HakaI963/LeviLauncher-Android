/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.os.Build;
import android.util.Log;
import android.view.View;

import org.json.JSONObject;

import java.io.File;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Main-process entry point of the virtual display feature.
 *
 * <p>Ported from android-virtual-screen's session manager + root backend entry, reduced to what
 * LeviLauncher needs: one virtual display, launched through a privileged helper process when
 * {@code su} works, otherwise created in-process with the window's own surface.
 *
 * <p>Every public method is safe to call from the UI thread and never throws: a failure is kept
 * in {@link #status()} and surfaced by {@link #getLastError()}.
 */
public final class VirtualDisplayManager {

    private static final String TAG = "VDisplayManager";

    /** Presentation of the hosted game. */
    public enum Mode {
        /** Virtual display off, Minecraft plays in its normal fullscreen activity. */
        OFF,
        /** Virtual display mirrored over the whole screen. */
        FULLSCREEN,
        /** Virtual display mirrored into a small window inside the launcher. */
        WINDOW,
        /** Virtual display mirrored into a draggable floating window over other apps. */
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

    /** Receives engine state changes and decoded frames on an arbitrary thread. */
    public interface Listener {
        /** The engine started, stopped or changed error state. */
        void onVDisplayStateChanged();

        /** A new frame of the hosted display is available. */
        void onVDisplayFrame(Bitmap frame);
    }

    private static final String PREFS = "vdisplay_settings";
    private static final String KEY_MODE = "mode";
    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/system/sbin/su", "/vendor/bin/su", "/debug_ramdisk/su", "/data/local/bin/su",
    };
    private static final int DEFAULT_WIDTH = 1280;
    private static final int DEFAULT_HEIGHT = 720;
    private static final int DEFAULT_DPI = 240;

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
    private volatile boolean rootProbed;
    private volatile boolean rootGranted;
    private volatile boolean gameRequested;
    private volatile boolean pendingLaunch;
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
     * Heuristic: Android 10+ and an {@code su} binary on the image. The real check runs
     * off the main thread — see {@link #probeRootAsync()}.
     */
    public boolean isSupported() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        if (rootProbed) return rootGranted;
        return rootBinaryPresent();
    }

    /** Runs the real {@code su -c id -u} probe in the background. */
    public void probeRootAsync() {
        worker.execute(() -> {
            try {
                boolean granted = RootShell.probeRoot();
                rootGranted = granted;
                rootProbed = true;
                if (!granted) lastError = "ROOT_PERMISSION_DENIED";
            } catch (Throwable failure) {
                rootProbed = true;
                rootGranted = false;
                lastError = code(failure);
            } finally {
                notifyState();
            }
        });
    }

    /** True when the privileged helper process is the active backend. */
    public boolean isPrivileged() {
        return engine.isPrivileged();
    }

    // ------------------------------------------------------------------ state

    public boolean isRunning() {
        return engine.isRunning();
    }

    /** Persisted presentation mode. */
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
                pendingLaunch = false;
                if (host != null) VDisplayWindow.detachOverlay(this, host);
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

    // ------------------------------------------------------------------ game host

    /**
     * Launches the existing Minecraft entry classes onto the virtual display.
     * Returns false when the feature is off or no display could be obtained in time.
     */
    public boolean startHostedGame() {
        try {
            if (!isSupported()) {
                lastError = rootBinaryPresent() ? "ANDROID_VERSION_UNSUPPORTED" : "ROOT_UNAVAILABLE";
                notifyState();
                return false;
            }
            if (!mode.isRunning()) setMode(Mode.WINDOW);
            gameRequested = true;
            if (engine.getDisplayId() > 0) return launchGameOnDisplay(engine.getDisplayId());
            // The display is still being created: launch as soon as it appears.
            pendingLaunch = true;
            requestStart();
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
        pendingLaunch = false;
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
            // Nothing else to do; a failed stop must not break the caller.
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
            boolean accepted = engine.resize(clamp(w, 320, 3840), clamp(h, 240, 2160));
            if (!accepted) lastError = "RESIZE_UNAVAILABLE";
            notifyState();
            return accepted;
        } catch (Throwable failure) {
            lastError = code(failure);
            return false;
        }
    }

    /** Latest frame of the hosted display, or null when idle or not decoded yet. */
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
            out.put("rootAvailable", isSupported());
            out.put("error", lastError == null ? JSONObject.NULL : lastError);
            out.put("privileged", engine.isPrivileged());
            out.put("mirror", engine.getMirrorKind());
            out.put("gameRequested", gameRequested);
            out.put("overlayAttached", VDisplayWindow.isOverlayAttached());
        } catch (Throwable failure) {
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
        return VDisplayWindow.create(this, activity);
    }

    /** Shows the floating (or fullscreen) overlay over other apps. */
    public void attachOverlay(Activity activity) {
        try {
            if (activity != null) host = activity;
            VDisplayWindow.attachOverlay(this, activity != null ? activity : host);
        } catch (Throwable failure) {
            lastError = code(failure);
            notifyState();
        }
    }

    public void detachOverlay() {
        try {
            VDisplayWindow.detachOverlay(this, host);
        } catch (Throwable ignored) {
            // Detaching a window that does not exist is not an error.
        }
    }

    // ------------------------------------------------------------------ internals

    void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    void removeListener(Listener listener) {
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

    private void requestStart() {
        if (!startQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                int width = preferences.getInt("width", DEFAULT_WIDTH);
                int height = preferences.getInt("height", DEFAULT_HEIGHT);
                int density = preferences.getInt("density", DEFAULT_DPI);
                engine.start(width, height, density);
                int displayId = engine.getDisplayId();
                if (displayId <= 0) {
                    lastError = engine.getLastError() != null ? engine.getLastError() : "DISPLAY_CREATE_FAILED";
                } else {
                    lastError = null;
                    if (pendingLaunch) {
                        pendingLaunch = false;
                        launchGameOnDisplay(displayId);
                    }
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

    private boolean launchGameOnDisplay(int displayId) {
        try {
            String error = VDisplayGameHost.launchOnDisplay(context, host, displayId);
            if (error != null) {
                lastError = error;
                notifyState();
                return false;
            }
            lastError = null;
            notifyState();
            return true;
        } catch (Throwable failure) {
            lastError = code(failure);
            Log.w(TAG, "game launch failed", failure);
            notifyState();
            return false;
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

    private static boolean rootBinaryPresent() {
        for (String path : SU_PATHS) {
            try {
                if (new File(path).exists()) return true;
            } catch (Throwable ignored) {
                // Ignore a single unreadable path.
            }
        }
        return false;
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
