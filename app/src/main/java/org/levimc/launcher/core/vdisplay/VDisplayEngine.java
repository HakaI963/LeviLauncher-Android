/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;
import android.view.Surface;

/**
 * Engine core of the virtual display.
 *
 * <p>Ported from {@code PrivilegedDisplayEngine} + {@code VirtualScreenBackend}: it owns the
 * display lifetime, the frame source, rotation, the wake policy and the idle release, and picks
 * the backend that can actually run on this ROM.
 *
 * <p>Backend selection mirrors the reference project: the root helper process is preferred and
 * the in-process {@code DisplayManager} display is the automatic fallback when root is missing or
 * the ROM refuses a privileged display.
 */
final class VDisplayEngine {

    private static final String TAG = "VDisplayEngine";

    /** Result of one engine operation that has no other return value. */
    interface Backend {
        boolean start(int width, int height, int density);

        void stop();

        boolean isRunning();

        int displayId();

        int width();

        int height();

        /** "root" for the privileged helper, "local" for the in-process fallback. */
        String mirrorKind();

        boolean resize(int width, int height);

        Bitmap capture(int timeoutMillis);

        String lastError();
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
    private volatile int displayId;
    private volatile int width;
    private volatile int height;
    /** Surface supplied by the visible window, used by the in-process fallback. */
    private volatile Surface windowSurface;

    VDisplayEngine(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
    }

    synchronized void start(int requestedWidth, int requestedHeight, int density) {
        if (isRunning()) return;
        lastError = null;
        width = requestedWidth;
        height = requestedHeight;

        if (RootShell.rootLikely()) {
            VDisplayRootBackend root = new VDisplayRootBackend(context, frames, this::onFrame,
                    this::onHelperGone, this::onHelperError);
            try {
                if (root.start(requestedWidth, requestedHeight, density)) {
                    backend = root;
                    privileged = true;
                    displayId = root.displayId();
                    width = root.width();
                    height = root.height();
                    notifyState();
                    return;
                }
                lastError = root.lastError();
                root.stop();
            } catch (Throwable failure) {
                lastError = VirtualDisplayManager.code(failure);
                Log.w(TAG, "privileged backend failed, falling back", failure);
                try {
                    root.stop();
                } catch (Throwable ignored) {
                    // Already dead.
                }
            }
        } else {
            lastError = "ROOT_UNAVAILABLE";
        }

        VDisplayLocalBackend local = new VDisplayLocalBackend(context, frames, this::onFrame,
                this::onHelperGone, this::onHelperError, windowSurface);
        try {
            if (local.start(requestedWidth, requestedHeight, density)) {
                backend = local;
                privileged = false;
                displayId = local.displayId();
                width = local.width();
                height = local.height();
                notifyState();
                return;
            }
            lastError = local.lastError() != null ? local.lastError() : lastError;
            local.stop();
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            Log.w(TAG, "local backend failed", failure);
        }
        displayId = 0;
        notifyState();
        callback.onEngineError(lastError != null ? lastError : "DISPLAY_CREATE_FAILED");
    }

    synchronized void stop() {
        Backend current = backend;
        backend = null;
        displayId = 0;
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
        return privileged;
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
            frames.clear();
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

    /** Supplies the SurfaceView surface used by the in-process fallback before it starts. */
    void setWindowSurface(Surface surface) {
        windowSurface = surface;
    }

    Surface getWindowSurface() {
        return windowSurface;
    }

    // ------------------------------------------------------------------ internal

    private void onFrame(Bitmap frame) {
        frames.put(frame);
        callback.onEngineFrame(frame);
    }

    private void onHelperGone() {
        Backend current = backend;
        if (current == null) return;
        if (!current.isRunning()) {
            displayId = 0;
            notifyState();
        }
    }

    private void onHelperError(String code) {
        lastError = code;
        callback.onEngineError(code);
    }

    private void notifyState() {
        callback.onEngineStateChanged();
    }
}
