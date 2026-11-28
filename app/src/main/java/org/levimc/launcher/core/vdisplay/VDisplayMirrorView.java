/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Draws mirrored frames of the virtual display and turns touches into game input.
 *
 * <p>Ports the frame fitting and coordinate mapping of {@code VirtualScreenViewport} and the
 * local-input gesture classification of {@code LiveDisplayView}'s compatibility path.
 */
final class VDisplayMirrorView extends View {

    /** Receives gestures already mapped to virtual display coordinates. */
    interface InputSink {
        void onTap(float x, float y);

        void onLongPress(float x, float y, int durationMs);

        void onSwipe(List<VDisplayGameBridge.Point> path, int durationMs);
    }

    private static final float SWIPE_THRESHOLD_DP = 12f;
    private static final int LONG_PRESS_MS = 500;
    private static final int MAX_POINTS = 48;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final float density;
    private final List<VDisplayGameBridge.Point> points = new ArrayList<>();

    private Bitmap frame;
    private int displayWidth = 1280;
    private int displayHeight = 720;
    private InputSink inputSink;
    private long downAt;
    private float downX;
    private float downY;

    VDisplayMirrorView(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        // Transparent, not black: in the app-created path the SurfaceView below shows the game and
        // this view only exists to catch touches and forward them into the game process.
        setBackgroundColor(Color.TRANSPARENT);
        setFocusable(false);
    }

    void setInputSink(InputSink sink) {
        inputSink = sink;
    }

    void setFrame(Bitmap next) {
        frame = next;
        invalidate();
    }

    void setDisplaySize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        if (width == displayWidth && height == displayHeight) return;
        displayWidth = width;
        displayHeight = height;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        RectF viewport = fit(getWidth(), getHeight());
        Bitmap current = frame;
        if (current == null || current.isRecycled() || viewport == null) return;
        canvas.drawBitmap(current, null, viewport, paint);
    }

    /** Scale-to-fit box of the display inside this view, letterboxed and centered. */
    private RectF fit(int viewWidth, int viewHeight) {
        if (viewWidth <= 0 || viewHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) return null;
        float scale = Math.min(viewWidth / (float) displayWidth, viewHeight / (float) displayHeight);
        float width = displayWidth * scale;
        float height = displayHeight * scale;
        float left = (viewWidth - width) / 2f;
        float top = (viewHeight - height) / 2f;
        return new RectF(left, top, left + width, top + height);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        InputSink sink = inputSink;
        if (sink == null) return false;
        RectF viewport = fit(getWidth(), getHeight());
        if (viewport == null) return false;
        float scale = viewport.width() / displayWidth;

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                points.clear();
                downAt = event.getEventTime();
                downX = event.getX();
                downY = event.getY();
                addPoint(sink, viewport, scale, event.getX(), event.getY());
                disallowIntercept(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                addPoint(sink, viewport, scale, event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_UP: {
                addPoint(sink, viewport, scale, event.getX(), event.getY());
                int duration = (int) Math.max(0, event.getEventTime() - downAt);
                float travel = (float) Math.hypot(event.getX() - downX, event.getY() - downY);
                dispatchGesture(sink, travel, duration);
                points.clear();
                disallowIntercept(false);
                performClick();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                points.clear();
                disallowIntercept(false);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void disallowIntercept(boolean disallow) {
        android.view.ViewParent parent = getParent();
        if (parent != null) parent.requestDisallowInterceptTouchEvent(disallow);
    }

    private void dispatchGesture(InputSink sink, float travel, int duration) {
        if (points.isEmpty()) return;
        float threshold = SWIPE_THRESHOLD_DP * density;
        if (travel > threshold && points.size() >= 2) {
            sink.onSwipe(new ArrayList<>(points), Math.max(100, Math.min(2000, duration)));
            return;
        }
        VDisplayGameBridge.Point start = points.get(0);
        if (duration >= LONG_PRESS_MS) {
            sink.onLongPress(start.x, start.y, Math.max(200, Math.min(2000, duration)));
        } else {
            sink.onTap(start.x, start.y);
        }
    }

    private void addPoint(InputSink sink, RectF viewport, float scale, float x, float y) {
        if (scale <= 0f) return;
        float displayX = (x - viewport.left) / scale;
        float displayY = (y - viewport.top) / scale;
        displayX = Math.max(0f, Math.min(displayWidth - 1, displayX));
        displayY = Math.max(0f, Math.min(displayHeight - 1, displayY));
        if (points.size() < MAX_POINTS) {
            points.add(new VDisplayGameBridge.Point(displayX, displayY));
        } else {
            points.set(points.size() - 1, new VDisplayGameBridge.Point(displayX, displayY));
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    /** Exposes the last touch time for idle accounting in the window host. */
    long lastTouchElapsed() {
        return SystemClock.elapsedRealtime();
    }
}
