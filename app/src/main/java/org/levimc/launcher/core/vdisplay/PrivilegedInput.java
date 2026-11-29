/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.annotation.SuppressLint;
import android.os.Build;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Root-only input injection, ported from {@code RootInputInjector}.
 *
 * <p>Every event carries the virtual display id, so input can never fall back to the phone's own
 * screen. Only this helper process injects; the launcher forwards gestures over the JSON protocol.
 */
final class PrivilegedInput implements AutoCloseable {

    private static final long TAP_PRESS_MS = 50L;
    private static final int SWIPE_STEP_MS = 8;

    private final int displayId;
    private final ReentrantLock lock = new ReentrantLock(true);
    private volatile MotionEvent activeTouch;
    private volatile boolean closed;

    PrivilegedInput(int displayId) {
        if (displayId <= 0) throw new IllegalArgumentException("INVALID_DISPLAY");
        this.displayId = displayId;
    }

    boolean tap(int x, int y) {
        return gesture(new int[][]{{x, y}}, 0);
    }

    boolean longPress(int x, int y, int durationMs) {
        return gesture(new int[][]{{x, y}, {x, y}}, Math.max(200, Math.min(2000, durationMs)));
    }

    boolean swipe(List<int[]> points, int durationMs) {
        if (points == null || points.size() < 2) return false;
        int[][] path = new int[points.size()][];
        for (int i = 0; i < points.size(); i++) {
            int[] point = points.get(i);
            if (point == null || point.length < 2) return false;
            path[i] = new int[]{point[0], point[1]};
        }
        return gesture(path, Math.max(100, Math.min(2000, durationMs)));
    }

    boolean key(int keyCode) {
        if (closed) return false;
        long now = SystemClock.uptimeMillis();
        boolean down = false;
        try {
            down = inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            if (Thread.currentThread().isInterrupted()) return false;
            return inject(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0)) && down;
        } catch (Throwable failure) {
            return false;
        } finally {
            if (!down) {
                try {
                    inject(new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0), false);
                } catch (Throwable ignored) {
                    // Best effort release.
                }
            }
        }
    }

    void cancel() {
        MotionEvent touch = activeTouch;
        if (touch == null) return;
        try {
            MotionEvent cancel = MotionEvent.obtain(touch.getDownTime(), SystemClock.uptimeMillis(),
                    MotionEvent.ACTION_CANCEL, touch.getX(), touch.getY(), 0);
            cancel.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            inject(cancel, false);
            cancel.recycle();
        } catch (Throwable ignored) {
            // Already released.
        } finally {
            activeTouch = null;
        }
    }

    private boolean gesture(int[][] points, int durationMs) {
        if (closed) return false;
        long downTime = SystemClock.uptimeMillis();
        float x = points[0][0];
        float y = points[0][1];
        boolean released = false;
        try {
            if (!motion(downTime, MotionEvent.ACTION_DOWN, x, y)) return false;
            if (durationMs == 0) {
                SystemClock.sleep(TAP_PRESS_MS);
            } else {
                long total = durationMs;
                int segments = Math.max(1, points.length - 1);
                long started = SystemClock.uptimeMillis();
                for (int index = 1; index < points.length; index++) {
                    float fromX = points[index - 1][0];
                    float fromY = points[index - 1][1];
                    float toX = points[index][0];
                    float toY = points[index][1];
                    long segmentEnd = total * index / segments;
                    while (SystemClock.uptimeMillis() - started < segmentEnd) {
                        if (Thread.currentThread().isInterrupted()) return false;
                        float fraction = Math.min(1f,
                                (SystemClock.uptimeMillis() - started - total * (index - 1) / segments)
                                        / (float) Math.max(1, segmentEnd - total * (index - 1) / segments));
                        x = fromX + (toX - fromX) * fraction;
                        y = fromY + (toY - fromY) * fraction;
                        if (!motion(downTime, MotionEvent.ACTION_MOVE, x, y)) return false;
                        SystemClock.sleep(SWIPE_STEP_MS);
                    }
                    x = toX;
                    y = toY;
                    if (!motion(downTime, MotionEvent.ACTION_MOVE, x, y)) return false;
                }
            }
            if (Thread.currentThread().isInterrupted()) return false;
            boolean up = motion(downTime, MotionEvent.ACTION_UP, x, y);
            released = true;
            return up;
        } finally {
            if (!released) {
                try {
                    motion(downTime, MotionEvent.ACTION_CANCEL, x, y, false);
                } catch (Throwable ignored) {
                    // Best effort cancel.
                }
            }
        }
    }

    private boolean motion(long downTime, int action, float x, float y) {
        return motion(downTime, action, x, y, true);
    }

    private boolean motion(long downTime, int action, float x, float y, boolean wait) {
        MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            return inject(event, wait);
        } finally {
            event.recycle();
        }
    }

    @SuppressLint("BlockedPrivateApi")
    private boolean inject(InputEvent event, boolean wait) {
        if (closed) return false;
        lock.lock();
        try {
            if (event instanceof MotionEvent) {
                MotionEvent previous = activeTouch;
                int action = ((MotionEvent) event).getActionMasked();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    activeTouch = null;
                } else {
                    activeTouch = MotionEvent.obtain((MotionEvent) event);
                }
                if (previous != null) previous.recycle();
            }
            InputEvent.class.getDeclaredMethod("setDisplayId", int.class).invoke(event, displayId);
            if (event instanceof KeyEvent) ((KeyEvent) event).setSource(InputDevice.SOURCE_KEYBOARD);
            Class<?> type = Build.VERSION.SDK_INT >= 34
                    ? Class.forName("android.hardware.input.InputManagerGlobal")
                    : Class.forName("android.hardware.input.InputManager");
            Object manager = type.getDeclaredMethod("getInstance").invoke(null);
            Object result = type.getMethod("injectInputEvent", InputEvent.class, int.class)
                    .invoke(manager, event, wait ? 2 : 0);
            return Boolean.TRUE.equals(result);
        } catch (Throwable failure) {
            return false;
        } finally {
            lock.unlock();
        }
    }

    boolean inject(InputEvent event) {
        return inject(event, true);
    }

    @Override
    public void close() {
        closed = true;
        cancel();
        MotionEvent touch = activeTouch;
        if (touch != null) {
            touch.recycle();
            activeTouch = null;
        }
    }
}
