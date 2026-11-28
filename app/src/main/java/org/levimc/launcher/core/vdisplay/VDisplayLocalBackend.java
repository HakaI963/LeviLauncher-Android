/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import org.json.JSONObject;

/**
 * App-created virtual display: the primary path.
 *
 * <p>Because the hosted game is our own activity in the {@code :game} process, the launcher can
 * create the display itself with {@link DisplayManager#createVirtualDisplay} and hand it the
 * Surface of a {@code SurfaceView} it owns. The game then renders straight into that window, no
 * root and no frame copying involved. Privileged engines stay available as a secondary path.
 */
final class VDisplayLocalBackend implements VDisplayEngine.Backend {

    private static final String TAG = "VDisplayLocal";
    private static final String DISPLAY_NAME = "levi-vdisplay";

    private final Context context;
    private final VDisplayFrameStore frames;
    private final VDisplayEngine.FrameSink frameSink;
    private final Runnable goneListener;
    private final VDisplayEngine.ErrorSink errorSink;

    private volatile Surface surface;
    private volatile VirtualDisplay display;
    private volatile String lastError;
    private volatile int width;
    private volatile int height;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    VDisplayLocalBackend(Context context, VDisplayFrameStore frames, VDisplayEngine.FrameSink frameSink,
                         Runnable goneListener, VDisplayEngine.ErrorSink errorSink, Surface surface) {
        this.context = context;
        this.frames = frames;
        this.frameSink = frameSink;
        this.goneListener = goneListener;
        this.errorSink = errorSink;
        this.surface = surface;
    }

    @Override
    public boolean start(int requestedWidth, int requestedHeight, int density) {
        // A null output surface is allowed by the platform: the display exists immediately and the
        // window's surface is attached later with setSurface() once the SurfaceView is laid out.
        Surface target = surface != null && surface.isValid() ? surface : null;
        try {
            DisplayManager manager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (manager == null) {
                lastError = "DISPLAY_MANAGER_UNAVAILABLE";
                return false;
            }
            VirtualDisplay created = manager.createVirtualDisplay(
                    DISPLAY_NAME, requestedWidth, requestedHeight, density, target, 0);
            if (created == null || created.getDisplay() == null) {
                lastError = "DISPLAY_CREATE_FAILED";
                return false;
            }
            display = created;
            width = requestedWidth;
            height = requestedHeight;
            lastError = null;
            return true;
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            Log.w(TAG, "createVirtualDisplay failed", failure);
            return false;
        }
    }

    /** App-created displays cannot move their output surface; the window moves instead. */
    void setSurface(Surface next) {
        surface = next;
        VirtualDisplay current = display;
        if (current == null || next == null || !next.isValid()) return;
        try {
            current.setSurface(next);
            lastError = null;
        } catch (Throwable failure) {
            // Older ROMs do not implement setSurface for app-created displays: the caller keeps
            // the last frame and reports DISPLAY_SURFACE_REJECTED in status().
            Log.w(TAG, "setSurface rejected", failure);
            lastError = "DISPLAY_SURFACE_REJECTED";
        }
    }

    @Override
    public void stop() {
        VirtualDisplay current = display;
        display = null;
        frames.clear();
        if (current != null) {
            try {
                current.release();
            } catch (Throwable failure) {
                Log.w(TAG, "release failed", failure);
            }
        }
    }

    @Override
    public boolean isRunning() {
        return display != null;
    }

    @Override
    public int displayId() {
        VirtualDisplay current = display;
        if (current == null || current.getDisplay() == null) return 0;
        return current.getDisplay().getDisplayId();
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public String mirrorKind() {
        return "local";
    }

    @Override
    public boolean resize(int newWidth, int newHeight) {
        VirtualDisplay current = display;
        if (current == null) return false;
        try {
            current.resize(newWidth, newHeight, context.getResources().getDisplayMetrics().densityDpi);
            width = newWidth;
            height = newHeight;
            return true;
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    /**
     * The game process owns the pixels, so the screenshot comes from the game bridge rather than
     * from a frame copy in this process.
     */
    @Override
    public Bitmap capture(int timeoutMillis) {
        Bitmap shot = VDisplayGameBridge.screenshot(context, timeoutMillis);
        if (shot != null) return shot;
        return frames.copy();
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public void setViewerVisible(boolean visible) {
        // Nothing to throttle: SurfaceFlinger composites the game straight into our window.
    }

    /** Exposed for diagnostics; never user visible. */
    JSONObject describe() {
        JSONObject out = new JSONObject();
        try {
            out.put("kind", "local");
            out.put("width", width).put("height", height).put("displayId", displayId());
        } catch (Throwable ignored) {
            // JSON is best effort.
        }
        return out;
    }
}
