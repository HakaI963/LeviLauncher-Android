/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Secondary path: the virtual display is created by a privileged helper process and frames come
 * back over a line-oriented JSON protocol.
 *
 * <p>Port of {@code RootBackend}: {@code su -c "app_process /system/bin <PrivilegedMain>"} with
 * line-delimited JSON requests and replies, plus unsolicited {@code event} lines. The privileged
 * side lives in {@link PrivilegedMain}.
 */
final class VDisplayRootBackend implements VDisplayEngine.Backend {

    private static final String TAG = "VDisplayRootBackend";
    private static final long CREATE_TIMEOUT_MS = 20_000L;
    private static final long COMMAND_TIMEOUT_MS = 8_000L;
    private static final long FRAME_TIMEOUT_MS = 5_000L;
    private static final long PREVIEW_INTERVAL_MS = 130L;

    private final Context context;
    private final VDisplayFrameStore frames;
    private final VDisplayEngine.FrameSink frameSink;
    private final Runnable goneListener;
    private final VDisplayEngine.ErrorSink errorSink;

    private final Object transport = new Object();
    private final Map<Long, PendingReply> pending = new HashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    private volatile Process process;
    private volatile BufferedWriter writer;
    private volatile BufferedReader reader;
    private volatile Thread readerThread;
    private volatile Thread pumpThread;
    private volatile boolean running;
    private volatile boolean viewerVisible;
    private volatile String lastError;
    private volatile int width;
    private volatile int height;
    private volatile int cachedDisplayId;

    VDisplayRootBackend(Context context, VDisplayFrameStore frames, VDisplayEngine.FrameSink frameSink,
                        Runnable goneListener, VDisplayEngine.ErrorSink errorSink) {
        this.context = context;
        this.frames = frames;
        this.frameSink = frameSink;
        this.goneListener = goneListener;
        this.errorSink = errorSink;
    }

    @Override
    public boolean start(int requestedWidth, int requestedHeight, int density) {
        String apk = context.getApplicationInfo().sourceDir;
        String command = "CLASSPATH=" + RootShell.quote(apk)
                + " app_process /system/bin " + PrivilegedMain.class.getName();
        try {
            Process child = RootShell.start(command);
            process = child;
            writer = new BufferedWriter(new OutputStreamWriter(child.getOutputStream(), "UTF-8"));
            reader = new BufferedReader(new InputStreamReader(child.getInputStream(), "UTF-8"));
            startThread("vdisplay-helper-stderr", () -> drainErrors(child.getErrorStream()));
            startReader();
            JSONObject create = new JSONObject();
            create.put("op", "create");
            create.put("width", requestedWidth);
            create.put("height", requestedHeight);
            create.put("density", density);
            create.put("rotation", 0);
            create.put("allowScreenOff", false);
            create.put("idleMinutes", 15);
            JSONObject reply = request(create, CREATE_TIMEOUT_MS);
            if (!reply.optBoolean("ok")) {
                lastError = reply.optString("error", "DISPLAY_CREATE_FAILED");
                return false;
            }
            width = reply.optInt("width", requestedWidth);
            height = reply.optInt("height", requestedHeight);
            cachedDisplayId = reply.optInt("displayId", 0);
            if (cachedDisplayId <= 0) {
                lastError = "INVALID_DISPLAY";
                return false;
            }
            running = true;
            lastError = null;
            startPump();
            return true;
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            Log.w(TAG, "privileged start failed", failure);
            stop();
            return false;
        }
    }

    @Override
    public void stop() {
        running = false;
        viewerVisible = false;
        cachedDisplayId = 0;
        try {
            if (process != null && process.isAlive()) request(closeRequest(), 1500);
        } catch (Throwable ignored) {
            // The helper may already be gone.
        }
        closeQuietly(writer);
        closeQuietly(reader);
        writer = null;
        reader = null;
        Process child = process;
        process = null;
        RootShell.closeQuietly(child);
        Thread pump = pumpThread;
        pumpThread = null;
        if (pump != null) pump.interrupt();
        Thread readerLocal = readerThread;
        readerThread = null;
        if (readerLocal != null) readerLocal.interrupt();
        synchronized (transport) {
            for (PendingReply reply : pending.values()) reply.fail("DISPLAY_GONE");
            pending.clear();
        }
    }

    @Override
    public boolean isRunning() {
        Process child = process;
        return running && child != null && child.isAlive();
    }

    @Override
    public int displayId() {
        return isRunning() ? cachedDisplayId : 0;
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
        return "root";
    }

    @Override
    public boolean resize(int newWidth, int newHeight) {
        try {
            JSONObject request = new JSONObject();
            request.put("op", "resize").put("width", newWidth).put("height", newHeight);
            JSONObject reply = request(request, COMMAND_TIMEOUT_MS);
            if (!reply.optBoolean("ok")) {
                lastError = reply.optString("error", "RESIZE_UNAVAILABLE");
                return false;
            }
            width = newWidth;
            height = newHeight;
            return true;
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    @Override
    public Bitmap capture(int timeoutMillis) {
        try {
            JSONObject request = new JSONObject();
            request.put("op", "frame").put("full", true);
            JSONObject reply = request(request, Math.max(2000, timeoutMillis));
            return decode(reply);
        } catch (Throwable failure) {
            return null;
        }
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public void setViewerVisible(boolean visible) {
        viewerVisible = visible;
    }

    // ------------------------------------------------------------------ input

    boolean tap(float x, float y) {
        try {
            JSONObject request = new JSONObject();
            request.put("op", "tap").put("x", Math.round(x)).put("y", Math.round(y));
            return request(request, COMMAND_TIMEOUT_MS).optBoolean("ok");
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    boolean longPress(float x, float y, int durationMs) {
        try {
            JSONObject request = new JSONObject();
            request.put("op", "long_press").put("x", Math.round(x)).put("y", Math.round(y))
                    .put("durationMs", durationMs);
            return request(request, COMMAND_TIMEOUT_MS).optBoolean("ok");
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    boolean swipe(List<VDisplayGameBridge.Point> path, int durationMs) {
        try {
            org.json.JSONArray points = new org.json.JSONArray();
            for (VDisplayGameBridge.Point point : path) {
                org.json.JSONArray pair = new org.json.JSONArray();
                pair.put(Math.round(point.x)).put(Math.round(point.y));
                points.put(pair);
            }
            JSONObject request = new JSONObject();
            request.put("op", "swipe").put("points", points).put("durationMs", durationMs);
            return request(request, COMMAND_TIMEOUT_MS).optBoolean("ok");
        } catch (Throwable failure) {
            lastError = VirtualDisplayManager.code(failure);
            return false;
        }
    }

    // ------------------------------------------------------------------ transport

    private void startReader() {
        Thread thread = new Thread(() -> {
            BufferedReader source = reader;
            if (source == null) return;
            try {
                String line;
                while ((line = source.readLine()) != null) {
                    if (line.isEmpty()) continue;
                    JSONObject message;
                    try {
                        message = new JSONObject(line);
                    } catch (Throwable malformed) {
                        continue;
                    }
                    long id = message.optLong("req", -1L);
                    if (id > 0) {
                        PendingReply reply;
                        synchronized (transport) {
                            reply = pending.remove(id);
                        }
                        if (reply != null) reply.complete(message);
                        continue;
                    }
                    handleEvent(message);
                }
            } catch (Throwable failure) {
                Log.w(TAG, "helper output ended", failure);
            } finally {
                boolean wasRunning = running;
                running = false;
                synchronized (transport) {
                    for (PendingReply reply : pending.values()) reply.fail("DISPLAY_GONE");
                    pending.clear();
                }
                if (wasRunning) {
                    errorSink.onError("DISPLAY_GONE");
                }
                goneListener.run();
            }
        }, "vdisplay-helper-reader");
        thread.setDaemon(true);
        readerThread = thread;
        thread.start();
    }

    private void handleEvent(JSONObject message) {
        String event = message.optString("event");
        if ("closed".equals(event) || "idleReleased".equals(event)) {
            running = false;
            errorSink.onError("idleReleased".equals(event) ? "DISPLAY_IDLE_RELEASED" : "DISPLAY_CLOSED");
            goneListener.run();
        } else if ("fatal".equals(event)) {
            lastError = message.optString("error", "DISPLAY_GONE");
            errorSink.onError(lastError);
        }
    }

    private void startThread(String name, Runnable body) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.start();
    }

    private void startPump() {
        Thread thread = new Thread(() -> {
            int failures = 0;
            while (running && !Thread.currentThread().isInterrupted()) {
                if (!viewerVisible) {
                    sleep(200);
                    continue;
                }
                try {
                    JSONObject request = new JSONObject();
                    request.put("op", "frame").put("full", false);
                    JSONObject reply = request(request, FRAME_TIMEOUT_MS);
                    Bitmap frame = decode(reply);
                    if (frame != null) {
                        failures = 0;
                        frames.put(frame);
                        frameSink.onFrame(frame);
                    } else {
                        failures++;
                    }
                } catch (Throwable failure) {
                    failures++;
                }
                if (failures >= 4) {
                    lastError = "DISPLAY_FRAME_PENDING";
                    break;
                }
                sleep(PREVIEW_INTERVAL_MS);
            }
        }, "vdisplay-helper-frames");
        thread.setDaemon(true);
        pumpThread = thread;
        thread.start();
    }

    private JSONObject request(JSONObject payload, long timeoutMillis) throws IOException {
        Process child = process;
        if (child == null || !child.isAlive()) throw new IOException("DISPLAY_GONE");
        long id = sequence.incrementAndGet();
        PendingReply pendingReply = new PendingReply();
        synchronized (transport) {
            pending.put(id, pendingReply);
            try {
                payload.put("req", id);
                BufferedWriter sink = writer;
                if (sink == null) throw new IOException("DISPLAY_GONE");
                sink.write(payload.toString());
                sink.newLine();
                sink.flush();
            } catch (Throwable failure) {
                pending.remove(id);
                throw new IOException("DISPLAY_GONE", failure);
            }
        }
        JSONObject reply = pendingReply.await(timeoutMillis);
        synchronized (transport) {
            pending.remove(id);
        }
        if (reply == null) throw new IOException("DISPLAY_ACTION_TIMEOUT");
        return reply;
    }

    private static JSONObject closeRequest() {
        JSONObject request = new JSONObject();
        try {
            request.put("op", "close");
        } catch (Throwable ignored) {
            // Never fails for a constant key.
        }
        return request;
    }

    private static Bitmap decode(JSONObject reply) {
        if (reply == null || reply.isNull("data")) return null;
        String data = reply.optString("data", null);
        if (data == null || data.isEmpty()) return null;
        try {
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Throwable failure) {
            return null;
        }
    }

    private void drainErrors(InputStream errorStream) {
        if (errorStream == null) return;
        try (InputStream stream = errorStream) {
            byte[] buffer = new byte[2048];
            while (stream.read(buffer) >= 0) {
                // The helper logs to stderr; draining keeps the pipe from blocking it.
            }
        } catch (Throwable ignored) {
            // Stream closed.
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Already closed.
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** One outstanding request/reply exchange. */
    private static final class PendingReply {
        private final Object lock = new Object();
        private JSONObject value;
        private String error;
        private boolean done;

        void complete(JSONObject reply) {
            synchronized (lock) {
                value = reply;
                done = true;
                lock.notifyAll();
            }
        }

        void fail(String code) {
            synchronized (lock) {
                error = code;
                done = true;
                lock.notifyAll();
            }
        }

        JSONObject await(long timeoutMillis) {
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutMillis);
            synchronized (lock) {
                while (!done) {
                    long remaining = deadline - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        lock.wait(remaining);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                return value;
            }
        }
    }
}
