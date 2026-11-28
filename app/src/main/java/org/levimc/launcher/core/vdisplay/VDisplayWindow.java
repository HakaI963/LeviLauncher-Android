/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.levimc.launcher.R;

/**
 * The small-window host of the virtual display.
 *
 * <p>Two presentations share one view: an in-app container for {@link
 * VirtualDisplayManager.Mode#WINDOW} that the launcher adds to its own layout, and a {@link
 * WindowManager} overlay for {@link VirtualDisplayManager.Mode#FLOATING} (draggable, resizable,
 * with close and expand controls) and {@link VirtualDisplayManager.Mode#FULLSCREEN}.
 *
 * <p>The {@code SurfaceView} inside the host is the output surface of the app-created virtual
 * display, so the game renders straight into the window with no frame copying. Mirror frames are
 * drawn on top only when the privileged backend is active.
 */
final class VDisplayWindow {

    private static final String PREFS = "vdisplay_settings";

    private static VDisplayWindow.HostView activeHost;
    private static WindowManager.LayoutParams overlayParams;
    private static WindowManager overlayManager;
    private static String unavailableReason;

    private VDisplayWindow() {
    }

    // ------------------------------------------------------------------ public surface

    /** Builds the in-app small window the launcher adds to a layout. */
    static View createView(VirtualDisplayManager manager, Activity activity) {
        HostView host = new HostView(manager, activity, false);
        activeHost = host;
        return host;
    }

    /** Shows the floating or full-screen overlay. */
    static void attachOverlay(VirtualDisplayManager manager, Activity activity) {
        Context context = manager.context();
        if (!canDrawOverlays(context)) {
            unavailableReason = "OVERLAY_PERMISSION_REQUIRED";
            throw new IllegalStateException("OVERLAY_PERMISSION_REQUIRED");
        }
        if (overlayManager != null && activeHost != null && activeHost.isOverlay()) {
            updateOverlayGeometry(manager, activeHost);
            return;
        }
        detachOverlay(manager, activity);
        WindowManager windowManager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) {
            unavailableReason = "WINDOW_SERVICE_UNAVAILABLE";
            throw new IllegalStateException("WINDOW_SERVICE_UNAVAILABLE");
        }
        HostView host = new HostView(manager, activity, true);
        WindowManager.LayoutParams params = overlayParams(manager, host);
        try {
            windowManager.addView(host, params);
        } catch (Throwable failure) {
            unavailableReason = "OVERLAY_ADD_FAILED";
            throw new IllegalStateException("OVERLAY_ADD_FAILED", failure);
        }
        overlayManager = windowManager;
        overlayParams = params;
        activeHost = host;
    }

    static void detachOverlay(VirtualDisplayManager manager, Activity activity) {
        HostView host = activeHost;
        WindowManager windowManager = overlayManager;
        overviewClear();
        if (host == null || !host.isOverlay() || windowManager == null) return;
        activeHost = null;
        try {
            host.detachFromWindow(windowManager);
        } catch (Throwable ignored) {
            // The window was already removed by the system.
        }
        try {
            manager.engine().attachSurface(null);
        } catch (Throwable ignored) {
            // Engine already stopped.
        }
    }

    /** Moves the overlay to a screen position; false when no overlay is attached. */
    static boolean move(VirtualDisplayManager manager, Activity activity, int x, int y) {
        HostView host = activeHost;
        WindowManager windowManager = overlayManager;
        if (host == null || !host.isOverlay() || windowManager == null || overlayParams == null) return false;
        overlayParams.x = x;
        overlayParams.y = y;
        try {
            windowManager.updateViewLayout(host, overlayParams);
            persistPosition(manager.context(), x, y);
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    /**
     * Makes sure some window host exists before the display is created: the in-app view when the
     * launcher already added it, otherwise the overlay.
     */
    static boolean ensureHost(VirtualDisplayManager manager, Activity activity) {
        HostView host = activeHost;
        if (host != null) return true;
        if (!canDrawOverlays(manager.context())) {
            unavailableReason = "OVERLAY_PERMISSION_REQUIRED";
            return false;
        }
        try {
            attachOverlay(manager, activity);
            return activeHost != null;
        } catch (Throwable failure) {
            if (unavailableReason == null) unavailableReason = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    /** Output surface of the active host, or null while it is not laid out yet. */
    static Surface hostSurface() {
        HostView host = activeHost;
        return host == null ? null : host.surfaceOrNull();
    }

    static boolean isOverlayAttached() {
        HostView host = activeHost;
        return host != null && host.isOverlay();
    }

    static boolean isViewAttached() {
        HostView host = activeHost;
        return host != null && !host.isOverlay();
    }

    static String hostUnavailableReason() {
        return unavailableReason != null ? unavailableReason : "WINDOW_HOST_UNAVAILABLE";
    }

    static boolean canDrawOverlays(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return Settings.canDrawOverlays(context);
            }
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    private static void overviewClear() {
        overlayManager = null;
        overlayParams = null;
    }

    // ------------------------------------------------------------------ overlay geometry

    private static WindowManager.LayoutParams overlayParams(VirtualDisplayManager manager, HostView host) {
        Context context = manager.context();
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        boolean fullscreen = manager.getMode() == VirtualDisplayManager.Mode.FULLSCREEN;
        int width = fullscreen ? ViewGroup.LayoutParams.MATCH_PARENT
                : Math.round(Math.min(metrics.widthPixels, metrics.heightPixels) * 0.72f);
        int height = fullscreen ? ViewGroup.LayoutParams.MATCH_PARENT
                : Math.round(Math.min(metrics.widthPixels, metrics.heightPixels) * 0.45f);
        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        WindowManager.LayoutParams params =
                new WindowManager.LayoutParams(width, height, type, flags, android.graphics.PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        params.x = preferences.getInt("x", Math.round(metrics.widthPixels * 0.05f));
        params.y = preferences.getInt("y", Math.round(metrics.heightPixels * 0.08f));
        params.setTitle("LeviLauncher virtual display");
        return params;
    }

    private static void updateOverlayGeometry(VirtualDisplayManager manager, HostView host) {
        WindowManager windowManager = overlayManager;
        if (windowManager == null || overlayParams == null) return;
        WindowManager.LayoutParams params = overlayParams(manager, host);
        params.x = overlayParams.x;
        params.y = overlayParams.y;
        overlayParams = params;
        try {
            windowManager.updateViewLayout(host, params);
        } catch (Throwable ignored) {
            // Window not attached.
        }
    }

    private static void persistPosition(Context context, int x, int y) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putInt("x", x).putInt("y", y).apply();
        } catch (Throwable ignored) {
            // Position persistence is cosmetic.
        }
    }

    // ------------------------------------------------------------------ host view

    /** Window content: surface output, mirrored frames, drag/resize chrome. */
    static final class HostView extends FrameLayout
            implements SurfaceHolder.Callback, VirtualDisplayManager.Listener,
            VDisplayMirrorView.InputSink {

        private final VirtualDisplayManager manager;
        private final Activity activity;
        private final boolean overlay;
        private final SurfaceView surfaceView;
        private final VDisplayMirrorView mirrorView;
        private final TextView titleView;
        private final View header;
        private final View resizeHandle;

        private boolean attached;
        private int dragStartX;
        private int dragStartY;
        private float dragTouchX;
        private float dragTouchY;
        private int resizeStartWidth;
        private int resizeStartHeight;

        HostView(VirtualDisplayManager manager, Activity activity, boolean overlay) {
            super(manager.context());
            this.manager = manager;
            this.activity = activity;
            this.overlay = overlay;

            GradientDrawable background = new GradientDrawable();
            background.setColor(Color.BLACK);
            background.setCornerRadius(dp(overlay ? 14 : 10));
            setBackground(background);
            setClipToOutline(true);

            surfaceView = new SurfaceView(getContext());
            surfaceView.getHolder().addCallback(this);
            addView(surfaceView, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            mirrorView = new VDisplayMirrorView(getContext());
            mirrorView.setInputSink(this);
            addView(mirrorView, new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            header = buildHeader();
            LayoutParams headerParams = new LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(34));
            headerParams.gravity = Gravity.TOP;
            addView(header, headerParams);

            titleView = (TextView) header.findViewWithTag("vdisplay_title");

            resizeHandle = new View(getContext());
            GradientDrawable handleBackground = new GradientDrawable();
            handleBackground.setColor(Color.argb(120, 255, 255, 255));
            handleBackground.setCornerRadius(dp(3));
            resizeHandle.setBackground(handleBackground);
            LayoutParams handleParams = new LayoutParams(dp(18), dp(18));
            handleParams.gravity = Gravity.BOTTOM | Gravity.END;
            handleParams.setMargins(0, 0, dp(8), dp(8));
            addView(resizeHandle, handleParams);
            resizeHandle.setVisibility(overlay ? VISIBLE : GONE);

            if (overlay) {
                installDrag();
                installResize();
            }
            tileTouchForwarding();
        }

        private LinearLayout buildHeader() {
            LinearLayout bar = new LinearLayout(getContext());
            bar.setOrientation(LinearLayout.HORIZONTAL);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            GradientDrawable barBackground = new GradientDrawable();
            barBackground.setColor(Color.argb(200, 18, 18, 20));
            bar.setBackground(barBackground);
            bar.setPadding(dp(10), 0, dp(6), 0);

            TextView title = new TextView(getContext());
            title.setTag("vdisplay_title");
            title.setText(R.string.vdisplay_window_title);
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            bar.addView(title, titleParams);

            if (overlay) {
                TextView expand = chromeButton(R.string.vdisplay_window_expand);
                expand.setOnClickListener(v -> {
                    VirtualDisplayManager.Mode next =
                            manager.getMode() == VirtualDisplayManager.Mode.FULLSCREEN
                                    ? VirtualDisplayManager.Mode.FLOATING
                                    : VirtualDisplayManager.Mode.FULLSCREEN;
                    manager.setMode(next);
                    updateOverlayGeometry(manager, this);
                });
                bar.addView(expand);
            }

            TextView close = chromeButton(R.string.vdisplay_window_close);
            close.setOnClickListener(v -> {
                // Closing the window ends the hosted session: the game cannot keep running on a
                // display nobody can see.
                manager.detachOverlay();
                manager.stopGame();
                manager.releaseGameDisplay();
            });
            bar.addView(close);
            return bar;
        }

        private TextView chromeButton(int textRes) {
            TextView button = new TextView(getContext());
            button.setText(textRes);
            button.setTextColor(Color.WHITE);
            button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            button.setPadding(dp(8), dp(4), dp(8), dp(4));
            button.setClickable(true);
            button.setFocusable(true);
            return button;
        }

        /** Header drag moves the overlay window. */
        @SuppressLint("ClickableViewAccessibility")
        private void installDrag() {
            header.setOnTouchListener((view, event) -> {
                WindowManager windowManager = overlayManager;
                if (windowManager == null || overlayParams == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragStartX = overlayParams.x;
                        dragStartY = overlayParams.y;
                        dragTouchX = event.getRawX();
                        dragTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        overlayParams.x = dragStartX + Math.round(event.getRawX() - dragTouchX);
                        overlayParams.y = dragStartY + Math.round(event.getRawY() - dragTouchY);
                        try {
                            windowManager.updateViewLayout(this, overlayParams);
                        } catch (Throwable ignored) {
                            return false;
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        persistPosition(getContext(), overlayParams.x, overlayParams.y);
                        return true;
                    default:
                        return false;
                }
            });
        }

        /** Corner handle resizes the virtual display and the window together. */
        @SuppressLint("ClickableViewAccessibility")
        private void installResize() {
            resizeHandle.setOnTouchListener((view, event) -> {
                WindowManager windowManager = overlayManager;
                if (windowManager == null || overlayParams == null) return false;
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        resizeStartWidth = overlayParams.width;
                        resizeStartHeight = overlayParams.height;
                        dragTouchX = event.getRawX();
                        dragTouchY = event.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        overlayParams.width = Math.max(dp(160),
                                resizeStartWidth + Math.round(event.getRawX() - dragTouchX));
                        overlayParams.height = Math.max(dp(120),
                                resizeStartHeight + Math.round(event.getRawY() - dragTouchY));
                        try {
                            windowManager.updateViewLayout(this, overlayParams);
                        } catch (Throwable ignored) {
                            return false;
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        int displayWidth = Math.max(640, mirrorView.getWidth() * 2);
                        int displayHeight = Math.max(360, mirrorView.getHeight() * 2);
                        manager.resize(displayWidth, displayHeight);
                        return true;
                    }
                    default:
                        return false;
                }
            });
        }

        private void tileTouchForwarding() {
            // Touches on the surface area are handled by the mirror view, which covers it.
            surfaceView.setOnTouchListener((view, event) -> false);
        }

        boolean isOverlay() {
            return overlay;
        }

        Surface surfaceOrNull() {
            SurfaceHolder holder = surfaceView.getHolder();
            Surface surface = holder.getSurface();
            return surface != null && surface.isValid() ? surface : null;
        }

        void detachFromWindow(WindowManager windowManager) {
            attached = false;
            manager.removeListener(this);
            try {
                windowManager.removeView(this);
            } catch (Throwable ignored) {
                // Already removed.
            }
        }

        // -------------------------------------------------------------- lifecycle

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!attached) {
                attached = true;
                manager.addListener(this);
                if (activity != null) manager.attachHost(activity);
                manager.engine().setViewerVisible(true);
            }
            refresh();
        }

        @Override
        protected void onDetachedFromWindow() {
            attached = false;
            manager.removeListener(this);
            manager.engine().setViewerVisible(false);
            super.onDetachedFromWindow();
        }

        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            manager.engine().attachSurface(holder.getSurface());
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            manager.engine().attachSurface(holder.getSurface());
            refresh();
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            mirrorView.setFrame(null);
        }

        // -------------------------------------------------------------- manager callbacks

        @Override
        public void onVDisplayStateChanged() {
            post(this::refresh);
        }

        @Override
        public void onVDisplayFrame(Bitmap frame) {
            post(() -> mirrorView.setFrame(frame));
        }

        private void refresh() {
            VDisplayEngine engine = manager.engine();
            mirrorView.setDisplaySize(engine.getWidth(), engine.getHeight());
            // The mirror view always stays on top: it draws mirrored frames for the privileged
            // backend and forwards touches to the game in the app-created backend.
            mirrorView.setVisibility(VISIBLE);
            if (!engine.isPrivileged()) mirrorView.setFrame(null);
            if (titleView != null) {
                titleView.setText(engine.isRunning()
                        ? getContext().getString(R.string.vdisplay_window_title_running, engine.getWidth(), engine.getHeight())
                        : getContext().getString(R.string.vdisplay_window_title));
            }
        }

        // -------------------------------------------------------------- input

        @Override
        public void onTap(float x, float y) {
            post(() -> {
                if (!manager.engine().injectTap(x, y)) {
                    VDisplayGameBridge.tap(getContext(), x, y);
                }
            });
        }

        @Override
        public void onLongPress(float x, float y, int durationMs) {
            post(() -> {
                if (!manager.engine().injectLongPress(x, y, durationMs)) {
                    VDisplayGameBridge.longPress(getContext(), x, y, durationMs);
                }
            });
        }

        @Override
        public void onSwipe(java.util.List<VDisplayGameBridge.Point> path, int durationMs) {
            post(() -> {
                if (!manager.engine().injectSwipe(path, durationMs)) {
                    VDisplayGameBridge.swipe(getContext(), path, durationMs);
                }
            });
        }

        private int dp(float value) {
            return Math.round(value * getResources().getDisplayMetrics().density);
        }
    }
}
