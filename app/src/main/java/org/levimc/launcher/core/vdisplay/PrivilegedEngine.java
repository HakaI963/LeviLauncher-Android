/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Point;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The privileged virtual display itself, ported from {@code PrivilegedDisplayEngine}.
 *
 * <p>Runs only inside the helper process ({@link PrivilegedMain}), which {@code app_process}
 * starts as root. It owns the display, the image reader frame source, input injection, rotation,
 * the wake lock policy and the idle release. No request may name a display: the display this
 * engine created is the only one it can ever touch.
 */
final class PrivilegedEngine implements AutoCloseable {

    private static final long IDLE_CHECK_MS = 10_000L;
    private static final int PREVIEW_MAX_EDGE = 720;

    private final Context context;
    private final DisplayManager displayManager;
    private final PowerManager powerManager;
    private final KeyguardManager keyguardManager;
    private final HandlerThread frameThread;
    private final Handler handler;
    private final Consumer<JSONObject> events;

    private VirtualDisplay display;
    private ImageReader reader;
    private PrivilegedFrames frames;
    private PrivilegedInput input;
    private PowerManager.WakeLock wakeLock;
    private long wakeRenewed;
    private int idleMinutes = 15;
    private String handleId = "";
    private boolean allowScreenOff;
    private volatile long touched = SystemClock.elapsedRealtime();

    private final Runnable idleCheck = new Runnable() {
        @Override
        public void run() {
            if (display == null) return;
            if (allowScreenOff && SystemClock.elapsedRealtime() - wakeRenewed >= 30_000L) renewWakeLock();
            if (idleMinutes > 0 && SystemClock.elapsedRealtime() - touched > idleMinutes * 60_000L) {
                releaseDisplay();
                emit(event("idleReleased"));
                return;
            }
            handler.postDelayed(this, IDLE_CHECK_MS);
        }
    };

    PrivilegedEngine(Consumer<JSONObject> events) {
        this.events = events;
        if (Looper.myLooper() == null) Looper.prepareMainLooper();
        context = systemContext();
        displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        keyguardManager = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        frameThread = new HandlerThread("levi-vdisplay-frames");
        frameThread.start();
        handler = new Handler(frameThread.getLooper());
    }

    // ------------------------------------------------------------------ protocol

    JSONObject create(JSONObject request) {
        synchronized (this) {
            if (display != null) return error("DISPLAY_ALREADY_ACTIVE");
            allowScreenOff = request.optBoolean("allowScreenOff", false);
            idleMinutes = Math.max(0, request.optInt("idleMinutes", 15));
            try {
                if (displayManager == null) return error("DISPLAY_MANAGER_UNAVAILABLE");
                int width = Math.max(320, Math.min(3840, request.optInt("width", 1280)));
                int height = Math.max(240, Math.min(2160, request.optInt("height", 720)));
                int density = Math.max(120, request.optInt("density", 240));
                reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3);
                frames = new PrivilegedFrames(reader, handler, null);
                display = displayManager.createVirtualDisplay("levi-vdisplay",
                        width, height, density, reader.getSurface(), flags());
                if (display == null || display.getDisplay() == null) {
                    releaseDisplay();
                    return error("DISPLAY_CREATE_FAILED");
                }
                int displayId = display.getDisplay().getDisplayId();
                if (displayId <= 0) {
                    releaseDisplay();
                    return error("INVALID_DISPLAY");
                }
                input = new PrivilegedInput(displayId);
                handleId = UUID.randomUUID().toString();
                applyRotation(request.optInt("rotation", 0));
                if (allowScreenOff) acquireWakeLock(displayId);
                touched = SystemClock.elapsedRealtime();
                handler.removeCallbacks(idleCheck);
                handler.postDelayed(idleCheck, IDLE_CHECK_MS);
                JSONObject reply = geometry();
                reply.put("ok", true);
                reply.put("handleId", handleId);
                reply.put("screenOff", allowScreenOff);
                return reply;
            } catch (Throwable failure) {
                releaseDisplay();
                return error(failure);
            }
        }
    }

    JSONObject execute(JSONObject request) {
        try {
            return dispatch(request);
        } catch (Throwable failure) {
            return error(failure);
        }
    }

    private JSONObject dispatch(JSONObject request) throws Exception {
        synchronized (this) {
            String action = request.optString("action", request.optString("op", ""));
            if ("close".equals(action)) {
                releaseDisplay();
                emit(event("closed"));
                JSONObject reply = new JSONObject();
                reply.put("ok", true);
                reply.put("closed", true);
                return reply;
            }
            if (display == null) return error("DISPLAY_GONE");
            if (!handleId.isEmpty() && request.has("handleId")
                    && !handleId.equals(request.optString("handleId"))) {
                return error("STALE_VIRTUAL_SCREEN");
            }
            touched = SystemClock.elapsedRealtime();
            if ("probe".equals(action)) {
                JSONObject reply = geometry();
                reply.put("ok", true);
                reply.put("interactive", powerManager != null && powerManager.isInteractive());
                reply.put("locked", keyguardManager != null && keyguardManager.isDeviceLocked());
                return reply;
            }
            if (!allowScreenOff && powerManager != null && !powerManager.isInteractive()) {
                return error("SCREEN_OFF_UNAVAILABLE");
            }
            switch (action) {
                case "frame":
                    return frame(request.optBoolean("full", false));
                case "resize": {
                    int width = Math.max(320, Math.min(3840, request.optInt("width", 1280)));
                    int height = Math.max(240, Math.min(2160, request.optInt("height", 720)));
                    display.resize(width, height, context.getResources().getDisplayMetrics().densityDpi);
                    JSONObject reply = geometry();
                    reply.put("ok", true);
                    return reply;
                }
                case "rotation": {
                    applyRotation(request.optInt("value", 0));
                    JSONObject reply = geometry();
                    reply.put("ok", true);
                    return reply;
                }
                case "tap": {
                    int[] point = point(request);
                    JSONObject reply = new JSONObject();
                    reply.put("ok", input != null && input.tap(point[0], point[1]));
                    return reply;
                }
                case "long_press": {
                    int[] point = point(request);
                    int duration = Math.max(200, Math.min(2000, request.optInt("durationMs", 600)));
                    JSONObject reply = new JSONObject();
                    reply.put("ok", input != null && input.longPress(point[0], point[1], duration));
                    return reply;
                }
                case "swipe": {
                    if (input == null) return error("INPUT_UNAVAILABLE");
                    JSONArray points = request.optJSONArray("points");
                    if (points == null || points.length() < 2) return error("INVALID_PATH");
                    List<int[]> path = new ArrayList<>();
                    for (int index = 0; index < points.length(); index++) {
                        JSONArray pair = points.optJSONArray(index);
                        if (pair == null || pair.length() < 2) return error("INVALID_PATH");
                        path.add(new int[]{pair.optInt(0, 0), pair.optInt(1, 0)});
                    }
                    int duration = Math.max(100, Math.min(2000, request.optInt("durationMs", 300)));
                    JSONObject reply = new JSONObject();
                    reply.put("ok", input.swipe(path, duration));
                    return reply;
                }
                case "key": {
                    int keyCode = request.optInt("keyCode", 0);
                    if (keyCode <= 0) return error("KEY_UNSUPPORTED");
                    JSONObject reply = new JSONObject();
                    reply.put("ok", input != null && input.key(keyCode));
                    return reply;
                }
                case "cancel":
                    if (input != null) input.cancel();
                    return ok();
                case "launch":
                    return launch(request);
                default:
                    return error("UNSUPPORTED_OPERATION");
            }
        }
    }

    // ------------------------------------------------------------------ internals

    private JSONObject frame(boolean full) throws Exception {
        if (frames == null) return error("DISPLAY_FRAME_PENDING");
        byte[] jpeg = frames.jpeg(full ? 0 : PREVIEW_MAX_EDGE, full ? 85 : 60);
        if (jpeg == null) return error("DISPLAY_FRAME_PENDING");
        JSONObject reply = geometry();
        reply.put("ok", true);
        reply.put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP));
        reply.put("seq", SystemClock.elapsedRealtime());
        return reply;
    }

    private JSONObject launch(JSONObject request) throws Exception {
        String component = request.optString("component", "");
        if (component.isEmpty() || component.contains(" ")) return error("INVALID_COMPONENT");
        int displayId = display.getDisplay().getDisplayId();
        String output = command(new String[]{"/system/bin/am", "start",
                "--display", String.valueOf(displayId), "-f", "0x18800000", "-n", component});
        if (output.contains("Error:") || output.contains("Activity not started")) {
            return error("DISPLAY_LAUNCH_REJECTED");
        }
        JSONObject reply = geometry();
        reply.put("ok", true);
        reply.put("component", component);
        return reply;
    }

    private JSONObject geometry() {
        JSONObject out = new JSONObject();
        try {
            if (display == null || display.getDisplay() == null) {
                out.put("ok", false);
                return out;
            }
            Display current = display.getDisplay();
            Point size = new Point();
            current.getRealSize(size);
            out.put("displayId", current.getDisplayId());
            out.put("width", size.x);
            out.put("height", size.y);
            out.put("rotation", current.getRotation());
        } catch (Throwable ignored) {
            // Callers treat a missing displayId as "no display".
        }
        return out;
    }

    private int[] point(JSONObject request) {
        int[] bounds = bounds();
        return point(request.optInt("x", 0), request.optInt("y", 0), bounds[0], bounds[1]);
    }

    private int[] point(int x, int y, int width, int height) {
        return new int[]{Math.max(0, Math.min(width - 1, x)), Math.max(0, Math.min(height - 1, y))};
    }

    private int[] bounds() {
        JSONObject geometry = geometry();
        int width = geometry.optInt("width", 720);
        int height = geometry.optInt("height", 1280);
        return new int[]{Math.max(1, width), Math.max(1, height)};
    }

    private int flags() {
        int flags = flag("VIRTUAL_DISPLAY_FLAG_PUBLIC")
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                | flag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH")
                | flag("VIRTUAL_DISPLAY_FLAG_TRUSTED")
                | flag("VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP")
                | flag("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT")
                | flag("VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL");
        if (Build.VERSION.SDK_INT >= 34) {
            flags |= flag("VIRTUAL_DISPLAY_FLAG_OWN_FOCUS")
                    | flag("VIRTUAL_DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED");
        }
        if (allowScreenOff) flags |= flag("VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED");
        return flags;
    }

    private void applyRotation(int rotation) {
        try {
            Object service = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null);
            Class<?> type = Class.forName("android.view.IWindowManager");
            int displayId = display.getDisplay().getDisplayId();
            try {
                type.getMethod("freezeDisplayRotation", int.class, int.class, String.class)
                        .invoke(service, displayId, rotation, "levi-vdisplay");
            } catch (NoSuchMethodException older) {
                type.getMethod("freezeDisplayRotation", int.class, int.class)
                        .invoke(service, displayId, rotation);
            }
        } catch (Throwable failure) {
            // Rotation control is optional: some ROMs hide the transaction entirely.
        }
    }

    private void acquireWakeLock(int displayId) {
        try {
            java.lang.reflect.Method method = PowerManager.class.getMethod("newWakeLock",
                    int.class, String.class, int.class);
            wakeLock = (PowerManager.WakeLock) method.invoke(powerManager, 0x1a, "Levi:vdisplay", displayId);
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(60_000L);
            wakeRenewed = SystemClock.elapsedRealtime();
        } catch (Throwable failure) {
            wakeLock = null;
        }
    }

    private void renewWakeLock() {
        try {
            if (wakeLock == null) return;
            wakeLock.acquire(60_000L);
            wakeRenewed = SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            // A refused wake lock only costs performance.
        }
    }

    private void emit(JSONObject message) {
        try {
            events.accept(message);
        } catch (Throwable ignored) {
            // The launcher may already be gone.
        }
    }

    private synchronized void releaseDisplay() {
        handler.removeCallbacks(idleCheck);
        if (frames != null) {
            try {
                frames.close();
            } catch (Throwable ignored) {
                // Already closed.
            }
            frames = null;
        }
        reader = null;
        if (input != null) {
            try {
                input.close();
            } catch (Throwable ignored) {
                // Already closed.
            }
            input = null;
        }
        if (display != null) {
            try {
                display.release();
            } catch (Throwable ignored) {
                // Already released.
            }
            display = null;
        }
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Throwable ignored) {
                // Already released.
            }
            wakeLock = null;
        }
        handleId = "";
    }

    /** Runs a fixed system command and returns its combined output. */
    private static String command(String[] argv) {
        Process process = null;
        try {
            process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            java.io.ByteArrayOutputStream sink = new java.io.ByteArrayOutputStream();
            java.io.InputStream stream = process.getInputStream();
            byte[] buffer = new byte[2048];
            int read;
            while ((read = stream.read(buffer)) >= 0) {
                if (sink.size() + read > 32_000) break;
                sink.write(buffer, 0, read);
            }
            if (!process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) return "";
            return sink.toString("UTF-8");
        } catch (Throwable failure) {
            return "";
        } finally {
            if (process != null) {
                try {
                    process.getInputStream().close();
                } catch (Throwable ignored) {
                    // Already closed.
                }
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // Already dead.
                }
            }
        }
    }

    @Override
    public void close() {
        releaseDisplay();
        try {
            handler.removeCallbacksAndMessages(null);
            frameThread.quitSafely();
        } catch (Throwable ignored) {
            // Thread already stopped.
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int flag(String name) {
        try {
            return DisplayManager.class.getField(name).getInt(null);
        } catch (Throwable failure) {
            return 0;
        }
    }

    private static JSONObject ok() {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
        } catch (Throwable ignored) {
            // Constant keys cannot fail.
        }
        return out;
    }

    private static JSONObject event(String name) {
        JSONObject out = new JSONObject();
        try {
            out.put("event", name);
        } catch (Throwable ignored) {
            // Constant keys cannot fail.
        }
        return out;
    }

    private static JSONObject error(String code) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", false);
            out.put("error", code);
        } catch (Throwable ignored) {
            // Constant keys cannot fail.
        }
        return out;
    }

    private static JSONObject error(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String message = cause.getMessage();
        JSONObject out = error(message != null && message.matches("[A-Z0-9_]+")
                ? message : "ROOT_OPERATION_FAILED");
        try {
            out.put("detail", cause.getClass().getSimpleName() + ": "
                    + (cause.getMessage() == null ? "" : cause.getMessage()));
        } catch (Throwable ignored) {
            // Detail is optional.
        }
        return out;
    }

    /** Builds a system context inside {@code app_process}, as the reference engine does. */
    private static Context systemContext() {
        try {
            initializeApplicationSharedMemory();
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object thread = activityThread.getMethod("systemMain").invoke(null);
            return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
        } catch (Throwable failure) {
            throw new IllegalStateException("SYSTEM_CONTEXT_UNAVAILABLE", failure);
        }
    }

    /**
     * {@code app_process} does not receive the shared-memory singleton installed by
     * {@code ActivityThread.bindApplication}, which newer platform releases read while obtaining
     * system services.
     */
    private static void initializeApplicationSharedMemory() {
        Class<?> type;
        try {
            type = Class.forName("com.android.internal.os.ApplicationSharedMemory");
        } catch (Throwable missing) {
            return;
        }
        try {
            type.getMethod("getInstance").invoke(null);
        } catch (Throwable failure) {
            try {
                Object memory = type.getMethod("create").invoke(null);
                type.getMethod("setInstance", type).invoke(null, memory);
            } catch (Throwable ignored) {
                // Releases differ; the singleton is best effort.
            }
        }
    }
}
