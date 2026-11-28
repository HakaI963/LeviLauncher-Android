/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;

import java.io.ByteArrayOutputStream;

/**
 * Frame source of the privileged display, ported from {@code VirtualScreenFrameCapture}.
 *
 * <p>The {@link ImageReader} drains the display surface without encoding, and a JPEG is produced
 * only when the launcher asks for one, so a static game costs nothing.
 */
final class PrivilegedFrames implements AutoCloseable {

    private static final int MAX_JPEG_BYTES = 2_000_000;

    private final ImageReader reader;
    private final Runnable invalidate;
    private final Object lock = new Object();
    private Image latest;
    private long version;
    private boolean closed;

    PrivilegedFrames(ImageReader reader, Handler handler, Runnable invalidate) {
        this.reader = reader;
        this.invalidate = invalidate;
        reader.setOnImageAvailableListener(source -> {
            Image image = null;
            try {
                image = source.acquireLatestImage();
            } catch (Throwable ignored) {
                // Reader closed while an image was pending.
            }
            if (image == null) return;
            Image previous;
            synchronized (lock) {
                if (closed) {
                    image.close();
                    return;
                }
                previous = latest;
                latest = image;
                version++;
            }
            if (previous != null) {
                try {
                    previous.close();
                } catch (Throwable ignored) {
                    // Already closed.
                }
            }
        }, handler);
    }

    /** Encodes the newest frame; {@code maxEdge <= 0} keeps the full resolution. */
    byte[] jpeg(int maxEdge, int quality) {
        Image image;
        long captured;
        synchronized (lock) {
            image = latest;
            captured = version;
            if (image == null || closed) return null;
        }
        Bitmap padded = null;
        Bitmap cropped = null;
        Bitmap scaled = null;
        try {
            Image.Plane plane = image.getPlanes()[0];
            if (plane.getPixelStride() != 4) return null;
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            int bufferWidth = rowStride / pixelStride;
            padded = Bitmap.createBitmap(bufferWidth, image.getHeight(), Bitmap.Config.ARGB_8888);
            padded.copyPixelsFromBuffer(plane.getBuffer().duplicate());
            cropped = Bitmap.createBitmap(padded, 0, 0, image.getWidth(), image.getHeight());
            Bitmap output = cropped;
            if (maxEdge > 0) {
                int longest = Math.max(cropped.getWidth(), cropped.getHeight());
                if (longest > maxEdge) {
                    float ratio = maxEdge / (float) longest;
                    scaled = Bitmap.createScaledBitmap(cropped,
                            Math.max(1, Math.round(cropped.getWidth() * ratio)),
                            Math.max(1, Math.round(cropped.getHeight() * ratio)), true);
                    output = scaled;
                }
            }
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            if (!output.compress(Bitmap.CompressFormat.JPEG, quality, sink)) return null;
            byte[] bytes = sink.toByteArray();
            if (bytes.length > MAX_JPEG_BYTES) return null;
            // A stale encoding is worthless: report the sequence the caller should match.
            synchronized (lock) {
                if (captured != version && latest == null) return null;
            }
            if (invalidate != null) invalidate.run();
            return bytes;
        } catch (Throwable failure) {
            return null;
        } finally {
            if (scaled != null && scaled != cropped) scaled.recycle();
            if (cropped != null && cropped != padded) cropped.recycle();
            if (padded != null) padded.recycle();
        }
    }

    /** Rotates a frame so it matches the display's current rotation. */
    static Bitmap upright(Bitmap source, int rotation) {
        if (source == null) return null;
        int degrees = 0;
        if (rotation == 1) degrees = 90;
        else if (rotation == 2) degrees = 180;
        else if (rotation == 3) degrees = 270;
        if (degrees == 0) return source;
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        try {
            return Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
        } catch (Throwable failure) {
            return source;
        }
    }

    @Override
    public void close() {
        Image image;
        synchronized (lock) {
            closed = true;
            image = latest;
            latest = null;
        }
        if (image != null) {
            try {
                image.close();
            } catch (Throwable ignored) {
                // Already closed.
            }
        }
        try {
            reader.setOnImageAvailableListener(null, null);
            reader.close();
        } catch (Throwable ignored) {
            // Reader already closed.
        }
    }
}
