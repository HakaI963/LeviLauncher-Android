/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;
import android.view.Surface;

/**
 * Engine core of the virtual display.
 *
 * <p>Backend order follows LeviLauncher's needs, not the reference project's: the display created
 * in-process on a SurfaceView we own is the primary path (the hosted game is our own activity, so
 * it needs no privileges at all), and the privileged helper process ported from
 * {@code PrivilegedDisplayEngine} is the optional secondary path used when no Surface is available
 * yet or when the in-process display is refused by the ROM.
 */
final class VDisplayEngine {

    private static final String TAG = "VDisplayEngine";

    interface FrameSink {
        void onFrame(Bitmap frame);
    }

    interface ErrorSink {
        void onError(String code);
    }

    /** One display backend: app-created Surface output, or the privileged helper process. */
    interface Backend {
        boolean start(int width, int height, int density);

        void stop();

        boolean isRunning();

        int displayId();

        int width();

        int height();

        /** "local" for the app-created display, "root" for the privileged helper. */
        String mirrorKind();

        boolean resize(int width, int height);

        Bitmap capture(int timeoutMillis);

        String lastError();

        default void setViewerVisible(boolean visible) {
            // Backends without a frame pump have nothing to throttle.
        }
    }

    interface Callback {
        void onEngineStateChanged();

        void onEngineFrame(Bitmap frame);

        void onEngineError(String code);
    }

    private final Context context;
    private final Callback callback;
    private final VDisplayFrameStore frames = new VDisplayFrameStore();

    private Backend backend;
    private volatile boolean privileged;
    private volatile String lastError;
    private volatile int width;
    private volatile int height;
    /** Surface supplied by the visible window; output of the app-created display. */
    private volatile Surface windowSurface;

    VDisplayEngine(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
    }

    /**
     * Creates the app-created display on {@code surface} (primary path) and returns its id,
     * or 0 when it could not be created.
     */
    synchronized int prepare(int requestedWidth, int requestedHeight, int density, Surface surface) {
        if (surface != null && surface.isValid()) windowSurface = surface;
        if (isRunning()) return getDisplayId();
        lastError = null;
        VDisplayLocalBackend local = new VDisplayLocalBackend(context, frames, this::onFrame,
                this::onSurfaceLost, this::onError, windowSurface);
        try {
            if (local.start(requestedWidth, requestedHeight, density)) {
                backend = local;
                privileged = false;
                width = local.width();
                height = local.height();
                notifyState();
                return local.displayId();
            }
            lastError = local.lastError() != null ? local.lastError() : "DISPLAY_CREATE_FAILED";
            local.stop();
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            Log.w(TAG, "app-created display failed", failure);
            try {
                local.stop();
            } catch (Throwable ignored) {
                // Already released.
            }
        }
        notifyState();
        callback.onEngineError(lastError);
        return 0;
    }

    /** Secondary path: a display owned by the root helper process. */
    synchronized boolean startPrivileged(int requestedWidth, int requestedHeight, int density) {
        if (isRunning()) return true;
        lastError = null;
        if (!RootShell.rootLikely() || !RootShell.probeRoot()) {
            lastError = "ROOT_UNAVAILABLE";
            return false;
        }
        VDisplayRootBackend root = new VDisplayRootBackend(context, frames, this::onFrame,
                this::onSurfaceLost, this::onError);
        try {
            if (root.start(requestedWidth, requestedHeight, density)) {
                backend = root;
                privileged = true;
                width = root.width();
                height = root.height();
                notifyState();
                return true;
            }
            lastError = root.lastError() != null ? root.lastError() : "DISPLAY_CREATE_FAILED";
            root.stop();
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            Log.w(TAG, "privileged display failed", failure);
            try {
                root.stop();
            } catch (Throwable ignored) {
                // Already released.
            }
        }
        notifyState();
        callback.onEngineError(lastError);
        return false;
    }

    /** Auto start used by {@link VirtualDisplayManager#setMode}: window surface first, then root. */
    synchronized boolean start(int requestedWidth, int requestedHeight, int density) {
        if (isRunning()) return true;
        Surface surface = windowSurface;
        if (surface != null && surface.isValid()
                && prepare(requestedWidth, requestedHeight, density, surface) > 0) {
            return true;
        }
        return startPrivileged(requestedWidth, requestedHeight, density);
    }

    synchronized void stop() {
        Backend current = backend;
        backend = null;
        privileged = false;
        frames.clear();
        if (current != null) {
            try {
                current.stop();
            } catch (Throwable failure) {
                Log.w(TAG, "stop failed", failure);
            }
        }
        notifyState();
    }

    boolean isRunning() {
        Backend current = backend;
        return current != null && current.isRunning();
    }

    boolean isPrivileged() {
        Backend current = backend;
        return current != null && privileged;
    }

    String getMirrorKind() {
        Backend current = backend;
        return current == null ? "none" : current.mirrorKind();
    }

    int getDisplayId() {
        Backend current = backend;
        return current == null ? 0 : current.displayId();
    }

    int getWidth() {
        Backend current = backend;
        return current == null ? width : current.width();
    }

    int getHeight() {
        Backend current = backend;
        return current == null ? height : current.height();
    }

    String getLastError() {
        Backend current = backend;
        if (current != null && current.lastError() != null) return current.lastError();
        return lastError;
    }

    boolean resize(int newWidth, int newHeight) {
        Backend current = backend;
        if (current == null) return false;
        boolean accepted = current.resize(newWidth, newHeight);
        if (accepted) {
            width = newWidth;
            height = newHeight;
            notifyState();
        }
        return accepted;
    }

    Bitmap capture() {
        Backend current = backend;
        if (current != null) {
            try {
                Bitmap fresh = current.capture(1500);
                if (fresh != null) return fresh;
            } catch (Throwable failure) {
                lastError = VirtualDisplayManager.code(failure);
            }
        }
        return frames.copy();
    }

    /** Registers the SurfaceView surface that will host the app-created display. */
    synchronized void attachSurface(Surface surface) {
        windowSurface = surface;
        Backend current = backend;
        if (current instanceof VDisplayLocalBackend && surface != null && surface.isValid()) {
            ((VDisplayLocalBackend) current).setSurface(surface);
        }
    }

    Surface getWindowSurface() {
        return windowSurface;
    }

    void setViewerVisible(boolean visible) {
        Backend current = backend;
        if (current != null) current.setViewerVisible(visible);
    }

    // ------------------------------------------------------------------ input

    /**
     * Input injection for the privileged backend, which owns the display and must receive the
     * events itself. The app-created path returns false: the caller forwards the gesture through
     * the in-game bridge instead.
     */
    boolean injectTap(float x, float y) {
        Backend current = backend;
        if (!(current instanceof VDisplayRootBackend)) return false;
        return ((VDisplayRootBackend) current).tap(x, y);
    }

    boolean injectLongPress(float x, float y, int durationMs) {
        Backend current = backend;
        if (!(current instanceof VDisplayRootBackend)) return false;
        return ((VDisplayRootBackend) current).longPress(x, y, durationMs);
    }

    boolean injectSwipe(java.util.List<VDisplayGameBridge.Point> path, int durationMs) {
        Backend current = backend;
        if (!(current instanceof VDisplayRootBackend)) return false;
        return ((VDisplayRootBackend) current).swipe(path, durationMs);
    }

    // ------------------------------------------------------------------ internal

    private void onFrame(Bitmap frame) {
        frames.put(frame);
        callback.onEngineFrame(frame);
    }

    private void onSurfaceLost() {
        Backend current = backend;
        if (current != null && !current.isRunning()) notifyState();
    }

    private void onError(String code) {
        lastError = code;
        callback.onEngineError(code);
    }

    private void notifyState() {
        callback.onEngineStateChanged();
    }
}
