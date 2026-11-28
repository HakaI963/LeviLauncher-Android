/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.graphics.Bitmap;

/** Keeps the newest decoded frame of the hosted display for {@code capture()} and re-draws. */
final class VDisplayFrameStore {

    private volatile Bitmap latest;
    private volatile long sequence;

    synchronized void put(Bitmap frame) {
        if (frame == null) return;
        latest = frame;
        sequence++;
    }

    synchronized Bitmap peek() {
        return latest;
    }

    /** Copy safe to hand to callers that may recycle or mutate their own bitmap. */
    synchronized Bitmap copy() {
        Bitmap current = latest;
        if (current == null || current.isRecycled()) return null;
        try {
            return current.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable failure) {
            return null;
        }
    }

    synchronized long sequence() {
        return sequence;
    }

    synchronized int width() {
        Bitmap current = latest;
        return current == null || current.isRecycled() ? 0 : current.getWidth();
    }

    synchronized int height() {
        Bitmap current = latest;
        return current == null || current.isRecycled() ? 0 : current.getHeight();
    }

    synchronized void clear() {
        latest = null;
    }
}
