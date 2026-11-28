package org.levimc.launcher.core.gamebridge;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import org.json.JSONObject;
import org.levimc.launcher.preloader.PreloaderInput;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The real {@link GameBridge}, living inside the {@code :game} process next to Minecraft.
 *
 * <p>{@link GameBridgeService} hands this object out through {@link GameBridgeBinder}; the launcher
 * process never touches it directly (only {@link GameBridgeClient}'s binder proxy does). The
 * activity reference comes from {@code MinecraftActivity} through
 * {@code GameBridgeService.attach(this)}.
 *
 * <p>Everything that must touch the view hierarchy runs on the main thread, and every one of those
 * hops is bounded by a timeout so a busy game can never wedge a binder thread: the fast default is
 * returned instead. Input is synthesised as real {@link MotionEvent}s with
 * {@code SOURCE_TOUCHSCREEN} and dispatched through {@code Activity.dispatchTouchEvent}, which is
 * the path {@code MinecraftActivity} uses to feed the native touch handler
 * ({@code PreloaderInput.onTouch}); dispatching straight at the decor view would skip that handler
 * and the game would ignore the gesture.
 */
public final class GameDeviceBridge implements GameBridge {

    private static final String TAG = "GameDeviceBridge";

    /** Long edge cap of a returned screenshot, in pixels. */
    private static final int MAX_SCREENSHOT_EDGE = 1440;
    /** How long a tap holds the finger down before the up event. */
    private static final long TAP_HOLD_MS = 60L;
    /** How long a synthetic input hop may wait for the main thread. */
    private static final long INPUT_TIMEOUT_MS = 1200L;
    /** How long a screenshot may wait for the main thread and PixelCopy. */
    private static final long SCREENSHOT_TIMEOUT_MS = 3000L;
    /** Upper bound of a synthesised gesture duration. */
    private static final int MAX_GESTURE_MS = 20000;
    /** Maximum number of logcat lines returned no matter what the caller asks for. */
    private static final int MAX_LOG_LINES = 2000;
    /** Stop reading logcat after this many characters to keep the reply small. */
    private static final int MAX_LOG_CHARS = 2 * 1024 * 1024;
    /** How long an ELF query may take before the caller gets a timeout document. */
    private static final long ELF_TIMEOUT_MS = 20000L;

    private static final GameDeviceBridge INSTANCE = new GameDeviceBridge();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile WeakReference<Activity> activityRef = new WeakReference<Activity>(null);

    private static final ExecutorService ELF_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "gamebridge-elf");
            thread.setDaemon(true);
            return thread;
        }
    });

    private GameDeviceBridge() {
    }

    /** Returns the process wide instance; there is exactly one game process at a time. */
    public static GameDeviceBridge get() {
        return INSTANCE;
    }

    /**
     * Binds the bridge to the running game activity.
     *
     * <p>Called from {@code GameBridgeService.attach(Activity)}; the last activity wins.
     *
     * @param activity the live Minecraft activity, ignored when {@code null}
     */
    public static void attachActivity(Activity activity) {
        if (activity == null) {
            return;
        }
        activityRef = new WeakReference<>(activity);
    }

    /** Forgets the game activity so every call returns its fast default again. */
    public static void detachActivity() {
        activityRef = new WeakReference<Activity>(null);
    }

    /** Returns the attached activity, or {@code null} when the game is not around. */
    public static Activity peekActivity() {
        WeakReference<Activity> reference = activityRef;
        Activity activity = reference == null ? null : reference.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        return activity;
    }

    // ------------------------------------------------------------ state queries

    /** True when a game activity is attached, alive and the service still considers it running. */
    @Override
    public boolean isGameRunning() {
        return GameBridgeService.isAttached() && peekActivity() != null;
    }

    /** Pid of this game process, or {@code -1} when no game is attached. */
    @Override
    public int getGamePid() {
        return isGameRunning() ? Process.myPid() : -1;
    }

    /** True when this side is reachable, i.e. the game is attached. */
    @Override
    public boolean isBridgeAvailable() {
        return isGameRunning();
    }

    // ------------------------------------------------------------- screenshots

    /** Captures the game surface (largest SurfaceView, else the window) downscaled to 1440 px. */
    @Override
    public Bitmap screenshot() {
        Activity activity = peekActivity();
        if (activity == null) {
            return null;
        }
        Bitmap raw = null;
        SurfaceView surfaceView = findLargestSurfaceView(activity);
        if (surfaceView != null) {
            raw = captureSurfaceView(surfaceView);
        }
        if (raw == null) {
            raw = captureWindow(activity);
        }
        if (raw == null) {
            return null;
        }
        return downscale(raw, MAX_SCREENSHOT_EDGE);
    }

    /** Width/height of the game surface in pixels as {@code [w, h]}, or {@code null}. */
    @Override
    public int[] surfaceSize() {
        final Activity activity = peekActivity();
        if (activity == null) {
            return null;
        }
        SurfaceView surfaceView = findLargestSurfaceView(activity);
        if (surfaceView != null) {
            final SurfaceView target = surfaceView;
            int[] size = onUi(new UiCall<int[]>() {
                @Override
                public int[] run() {
                    return new int[]{target.getWidth(), target.getHeight()};
                }
            }, INPUT_TIMEOUT_MS);
            if (size != null && size[0] > 0 && size[1] > 0) {
                return size;
            }
        }
        return onUi(new UiCall<int[]>() {
            @Override
            public int[] run() {
                View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
                if (decor == null) {
                    return null;
                }
                return new int[]{decor.getWidth(), decor.getHeight()};
            }
        }, INPUT_TIMEOUT_MS);
    }

    /** Finds the largest visible SurfaceView under the activity's content view. */
    private static SurfaceView findLargestSurfaceView(Activity activity) {
        final Activity target = activity;
        List<SurfaceView> found = onUi(new UiCall<List<SurfaceView>>() {
            @Override
            public List<SurfaceView> run() {
                View decor = target.getWindow() == null ? null : target.getWindow().peekDecorView();
                if (decor == null) {
                    return new ArrayList<>();
                }
                List<SurfaceView> out = new ArrayList<>();
                collectSurfaceViews(decor, out, 0);
                return out;
            }
        }, INPUT_TIMEOUT_MS);
        if (found == null || found.isEmpty()) {
            return null;
        }
        SurfaceView best = null;
        long bestArea = 0L;
        for (SurfaceView candidate : found) {
            if (!candidate.isShown() || candidate.getVisibility() != View.VISIBLE) {
                continue;
            }
            Surface surface = candidate.getHolder() == null ? null : candidate.getHolder().getSurface();
            if (surface == null || !surface.isValid()) {
                continue;
            }
            long area = (long) candidate.getWidth() * (long) candidate.getHeight();
            if (area > bestArea) {
                bestArea = area;
                best = candidate;
            }
        }
        return best;
    }

    /** Walks the view tree collecting SurfaceViews, bounded to a sane depth. */
    private static void collectSurfaceViews(View view, List<SurfaceView> out, int depth) {
        if (view == null || depth > 32) {
            return;
        }
        if (view instanceof SurfaceView) {
            out.add((SurfaceView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            int count = group.getChildCount();
            for (int i = 0; i < count; i++) {
                collectSurfaceViews(group.getChildAt(i), out, depth + 1);
            }
        }
    }

    /** PixelCopy from one SurfaceView; {@code null} when the surface is gone or copy fails. */
    private Bitmap captureSurfaceView(final SurfaceView surfaceView) {
        int[] size = onUi(new UiCall<int[]>() {
            @Override
            public int[] run() {
                Surface surface = surfaceView.getHolder() == null ? null : surfaceView.getHolder().getSurface();
                if (surface == null || !surface.isValid()) {
                    return null;
                }
                if (surfaceView.getWidth() <= 0 || surfaceView.getHeight() <= 0) {
                    return null;
                }
                return new int[]{surfaceView.getWidth(), surfaceView.getHeight()};
            }
        }, INPUT_TIMEOUT_MS);
        if (size == null || size[0] <= 0 || size[1] <= 0) {
            return null;
        }
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            Log.w(TAG, "screenshot: cannot allocate " + size[0] + "x" + size[1] + " bitmap", t);
            return null;
        }
        if (requestPixelCopySurface(surfaceView, bitmap)) {
            return bitmap;
        }
        bitmap.recycle();
        return null;
    }

    /** Requests a PixelCopy of a SurfaceView into {@code bitmap} and waits for it. */
    private boolean requestPixelCopySurface(SurfaceView surfaceView, Bitmap bitmap) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Integer> result = new AtomicReference<>();
        try {
            android.view.PixelCopy.request(surfaceView, bitmap, new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int copyResult) {
                    result.set(copyResult);
                    latch.countDown();
                }
            }, MAIN);
        } catch (Throwable t) {
            Log.w(TAG, "screenshot: PixelCopy(SurfaceView) request failed", t);
            return false;
        }
        return awaitPixelCopy(latch, result, "SurfaceView");
    }

    /** Falls back to copying the whole window, which also covers TextureView rendering. */
    private Bitmap captureWindow(final Activity activity) {
        int[] size = onUi(new UiCall<int[]>() {
            @Override
            public int[] run() {
                Window window = activity.getWindow();
                View decor = window == null ? null : window.peekDecorView();
                if (decor == null || decor.getWidth() <= 0 || decor.getHeight() <= 0) {
                    return null;
                }
                return new int[]{decor.getWidth(), decor.getHeight()};
            }
        }, INPUT_TIMEOUT_MS);
        if (size == null || size[0] <= 0 || size[1] <= 0) {
            return null;
        }
        Bitmap bitmap;
        try {
            bitmap = Bitmap.createBitmap(size[0], size[1], Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            return null;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Integer> result = new AtomicReference<>();
        try {
            android.view.PixelCopy.request(activity.getWindow(), bitmap,
                    new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int copyResult) {
                            result.set(copyResult);
                            latch.countDown();
                        }
                    }, MAIN);
        } catch (Throwable t) {
            Log.w(TAG, "screenshot: PixelCopy(Window) request failed", t);
            bitmap.recycle();
            return null;
        }
        if (awaitPixelCopy(latch, result, "Window")) {
            return bitmap;
        }
        bitmap.recycle();
        return null;
    }

    /** Waits for a PixelCopy callback and reports success. */
    private boolean awaitPixelCopy(CountDownLatch latch, AtomicReference<Integer> result, String what) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // The callback is delivered on the main thread; waiting here would deadlock it.
            Log.w(TAG, "screenshot: refusing to block the main thread on PixelCopy(" + what + ")");
            return false;
        }
        try {
            if (!latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "screenshot: PixelCopy(" + what + ") timed out");
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        Integer code = result.get();
        if (code == null || code != android.view.PixelCopy.SUCCESS) {
            Log.w(TAG, "screenshot: PixelCopy(" + what + ") result=" + code);
            return false;
        }
        return true;
    }

    /** Shrinks a bitmap so its long edge is at most {@code maxEdge} and makes it ARGB_8888. */
    private static Bitmap downscale(Bitmap source, int maxEdge) {
        if (source == null) {
            return null;
        }
        int width = source.getWidth();
        int height = source.getHeight();
        int longEdge = Math.max(width, height);
        Bitmap scaled = source;
        try {
            if (longEdge > maxEdge && longEdge > 0) {
                float ratio = (float) maxEdge / (float) longEdge;
                int targetWidth = Math.max(1, Math.round(width * ratio));
                int targetHeight = Math.max(1, Math.round(height * ratio));
                scaled = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true);
                if (scaled != source) {
                    source.recycle();
                }
            }
            if (scaled.getConfig() != Bitmap.Config.ARGB_8888) {
                Bitmap converted = scaled.copy(Bitmap.Config.ARGB_8888, false);
                if (converted != null) {
                    if (scaled != converted) {
                        scaled.recycle();
                    }
                    scaled = converted;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "screenshot: downscale failed", t);
        }
        return scaled;
    }

    // ------------------------------------------------------------------- input

    /** Taps once at {@code (x, y)}. */
    @Override
    public boolean tap(final int x, final int y) {
        final Activity activity = peekActivity();
        if (activity == null) {
            return false;
        }
        final boolean[] results = new boolean[2];
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = MAIN.post(new Runnable() {
            @Override
            public void run() {
                final long downTime = SystemClock.uptimeMillis();
                results[0] = dispatchTouch(activity, MotionEvent.ACTION_DOWN, downTime, downTime, x, y);
                MAIN.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            results[1] = dispatchTouch(activity, MotionEvent.ACTION_UP, downTime,
                                    SystemClock.uptimeMillis(), x, y);
                        } finally {
                            latch.countDown();
                        }
                    }
                }, TAP_HOLD_MS);
            }
        });
        if (!posted) {
            return false;
        }
        return awaitLatch(latch, INPUT_TIMEOUT_MS + TAP_HOLD_MS) && (results[0] || results[1]);
    }

    /** Drags from {@code (x1, y1)} to {@code (x2, y2)} with timed ACTION_MOVE events. */
    @Override
    public boolean swipe(final int x1, final int y1, final int x2, final int y2, int durationMs) {
        final Activity activity = peekActivity();
        if (activity == null) {
            return false;
        }
        final int duration = Math.max(1, Math.min(durationMs <= 0 ? 200 : durationMs, MAX_GESTURE_MS));
        final int steps = Math.max(2, Math.min(60, duration / 16 + 1));
        final long stepDelay = Math.max(4L, duration / steps);
        final boolean[] handled = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = MAIN.post(new Runnable() {
            @Override
            public void run() {
                final long downTime = SystemClock.uptimeMillis();
                handled[0] = dispatchTouch(activity, MotionEvent.ACTION_DOWN, downTime, downTime, x1, y1);
                for (int i = 1; i <= steps; i++) {
                    final int step = i;
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            float fraction = (float) step / (float) steps;
                            float x = x1 + (x2 - x1) * fraction;
                            float y = y1 + (y2 - y1) * fraction;
                            if (dispatchTouch(activity, MotionEvent.ACTION_MOVE, downTime,
                                    SystemClock.uptimeMillis(), x, y)) {
                                handled[0] = true;
                            }
                        }
                    }, stepDelay * step);
                }
                MAIN.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (dispatchTouch(activity, MotionEvent.ACTION_UP, downTime,
                                    SystemClock.uptimeMillis(), x2, y2)) {
                                handled[0] = true;
                            }
                        } finally {
                            latch.countDown();
                        }
                    }
                }, stepDelay * steps + 30L);
            }
        });
        if (!posted) {
            return false;
        }
        return awaitLatch(latch, duration + INPUT_TIMEOUT_MS + 500L) && handled[0];
    }

    /** Presses and holds {@code (x, y)} for {@code durationMs}, keeping the touch alive with MOVEs. */
    @Override
    public boolean longPress(final int x, final int y, int durationMs) {
        final Activity activity = peekActivity();
        if (activity == null) {
            return false;
        }
        final int duration = Math.max(200, Math.min(durationMs <= 0 ? 600 : durationMs, MAX_GESTURE_MS));
        final long keepAliveDelay = 120L;
        final int keepAliveSteps = Math.max(1, (int) (duration / keepAliveDelay));
        final boolean[] handled = new boolean[1];
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = MAIN.post(new Runnable() {
            @Override
            public void run() {
                final long downTime = SystemClock.uptimeMillis();
                handled[0] = dispatchTouch(activity, MotionEvent.ACTION_DOWN, downTime, downTime, x, y);
                for (int i = 1; i <= keepAliveSteps; i++) {
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (dispatchTouch(activity, MotionEvent.ACTION_MOVE, downTime,
                                    SystemClock.uptimeMillis(), x, y)) {
                                handled[0] = true;
                            }
                        }
                    }, keepAliveDelay * i);
                }
                MAIN.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            if (dispatchTouch(activity, MotionEvent.ACTION_UP, downTime,
                                    SystemClock.uptimeMillis(), x, y)) {
                                handled[0] = true;
                            }
                        } finally {
                            latch.countDown();
                        }
                    }
                }, duration);
            }
        });
        if (!posted) {
            return false;
        }
        return awaitLatch(latch, duration + INPUT_TIMEOUT_MS) && handled[0];
    }

    /** Sends one key down/up pair through the activity's key dispatch path. */
    @Override
    public boolean key(final int keyCode) {
        final Activity activity = peekActivity();
        if (activity == null) {
            return false;
        }
        final boolean[] handled = new boolean[2];
        Boolean ok = onUi(new UiCall<Boolean>() {
            @Override
            public Boolean run() {
                long now = SystemClock.uptimeMillis();
                KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
                KeyEvent up = new KeyEvent(now, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0);
                down.setSource(InputDevice.SOURCE_KEYBOARD);
                up.setSource(InputDevice.SOURCE_KEYBOARD);
                handled[0] = activity.dispatchKeyEvent(down);
                handled[1] = activity.dispatchKeyEvent(up);
                return Boolean.TRUE;
            }
        }, INPUT_TIMEOUT_MS);
        return ok != null && (handled[0] || handled[1]);
    }

    /**
     * Types {@code text} into the game.
     *
     * <p>Prefers {@code PreloaderInput.onTextInput}, the very call the hidden preloader EditText
     * commits to, so the text lands in the native text box. When the native side rejects it the
     * characters are replayed as key events through {@code PreloaderInput.onKeyEvent}.
     */
    @Override
    public boolean text(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        try {
            if (PreloaderInput.onTextInput(text)) {
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "text: onTextInput failed", t);
        }
        boolean any = false;
        for (int i = 0; i < text.length(); i++) {
            any |= typeChar(text.charAt(i));
        }
        return any;
    }

    /** Replays one character as a down/up key pair for the native text box. */
    private static boolean typeChar(char value) {
        int keyCode;
        if (value >= 'a' && value <= 'z') {
            keyCode = KeyEvent.KEYCODE_A + (value - 'a');
        } else if (value >= 'A' && value <= 'Z') {
            keyCode = KeyEvent.KEYCODE_A + (value - 'A');
        } else if (value >= '0' && value <= '9') {
            keyCode = KeyEvent.KEYCODE_0 + (value - '0');
        } else if (value == ' ') {
            keyCode = KeyEvent.KEYCODE_SPACE;
        } else if (value == '\n') {
            keyCode = KeyEvent.KEYCODE_ENTER;
        } else {
            return false;
        }
        try {
            boolean down = PreloaderInput.onKeyEvent(keyCode, value, true);
            boolean up = PreloaderInput.onKeyEvent(keyCode, value, false);
            return down || up;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Builds one single pointer touch event and dispatches it on the main thread. */
    private boolean dispatchTouch(Activity activity, int action, long downTime, long eventTime,
                                  float x, float y) {
        MotionEvent event = null;
        try {
            MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[]{
                    new MotionEvent.PointerProperties()
            };
            properties[0].id = 0;
            properties[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[]{
                    new MotionEvent.PointerCoords()
            };
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = 1f;
            coords[0].size = 1f;
            event = MotionEvent.obtain(downTime, eventTime, action, 1, properties, coords,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            if (event == null) {
                return false;
            }
            return activity.dispatchTouchEvent(event);
        } catch (Throwable t) {
            Log.w(TAG, "input: touch dispatch failed", t);
            return false;
        } finally {
            if (event != null) {
                event.recycle();
            }
        }
    }

    // ------------------------------------------------------------------ logcat

    /** Returns the tail of this process' logcat, at most {@code maxLines} lines (cap 2000). */
    @Override
    public String gameLogTail(int maxLines) {
        int limit = maxLines <= 0 ? 200 : Math.min(maxLines, MAX_LOG_LINES);
        ProcessBuilder builder = new ProcessBuilder(logcatBinary(), "-d", "-v", "threadtime",
                "--pid", String.valueOf(Process.myPid()));
        builder.redirectErrorStream(true);
        java.lang.Process process = null;
        BufferedReader reader = null;
        ArrayDeque<String> lines = new ArrayDeque<>(limit + 1);
        long chars = 0;
        try {
            process = builder.start();
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                lines.addLast(line);
                if (lines.size() > limit) {
                    lines.removeFirst();
                }
                chars += line.length();
                if (chars > MAX_LOG_CHARS) {
                    break;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "logcat: read failed", t);
            return "";
        } finally {
            closeQuietly(reader);
            if (process != null) {
                try {
                    process.destroy();
                    process.waitFor(1, TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                    // The dump is already read; a lingering child is not worth blocking on.
                }
            }
        }
        StringBuilder sb = new StringBuilder(chars > MAX_LOG_CHARS ? MAX_LOG_CHARS : (int) Math.min(chars, 1 << 20));
        for (String line : lines) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString();
    }

    /** Picks the logcat binary of this device. */
    private static String logcatBinary() {
        File system = new File("/system/bin/logcat");
        return system.isFile() ? system.getAbsolutePath() : "logcat";
    }

    // --------------------------------------------------------------------- ELF

    /** Lists ELF symbols matching {@code filter} as JSON (see {@link ElfTools#symbolsJson}). */
    @Override
    public String elfSymbols(final String libPath, final String filter, final int limit) {
        return runElf(new ElfTask() {
            @Override
            public String run() {
                return ElfTools.symbolsJson(resolveLibPath(libPath), filter, limit);
            }
        });
    }

    /** Resolves one symbol or address as JSON (see {@link ElfTools#symbolOffsetJson}). */
    @Override
    public String elfSymbolOffset(final String libPath, final String symbol) {
        return runElf(new ElfTask() {
            @Override
            public String run() {
                return ElfTools.symbolOffsetJson(resolveLibPath(libPath), symbol);
            }
        });
    }

    /** Scans executable segments for a wildcard pattern as JSON (see {@link ElfTools#scanSignatureJson}). */
    @Override
    public String elfScanSignature(final String libPath, final String hexPattern, final int maxHits) {
        return runElf(new ElfTask() {
            @Override
            public String run() {
                return ElfTools.scanSignatureJson(resolveLibPath(libPath), hexPattern, maxHits);
            }
        });
    }

    /** Lists printable strings matching {@code filter} as JSON (see {@link ElfTools#stringsJson}). */
    @Override
    public String elfStrings(final String libPath, final String filter, final int limit) {
        return runElf(new ElfTask() {
            @Override
            public String run() {
                return ElfTools.stringsJson(resolveLibPath(libPath), filter, limit);
            }
        });
    }

    /** Describes program headers and sections as JSON (see {@link ElfTools#segmentsJson}). */
    @Override
    public String elfSegments(final String libPath) {
        return runElf(new ElfTask() {
            @Override
            public String run() {
                return ElfTools.segmentsJson(resolveLibPath(libPath));
            }
        });
    }

    /** One ELF job executed on the dedicated single worker so scans never run concurrently. */
    private interface ElfTask {
        String run();
    }

    /** Runs an ELF job on the worker thread, bounding how long a caller can wait. */
    private String runElf(final ElfTask task) {
        Future<String> future = ELF_EXECUTOR.submit(new Callable<String>() {
            @Override
            public String call() {
                try {
                    String result = task.run();
                    return result == null ? "{\"ok\":false,\"error\":\"no result\"}" : result;
                } catch (Throwable t) {
                    return failureJson(t);
                }
            }
        });
        try {
            String result = future.get(ELF_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return result == null ? "{\"ok\":false,\"error\":\"no result\"}" : result;
        } catch (TimeoutException e) {
            future.cancel(true);
            return "{\"ok\":false,\"error\":\"ELF query timed out after " + ELF_TIMEOUT_MS + " ms\"}";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{\"ok\":false,\"error\":\"interrupted\"}";
        } catch (Throwable t) {
            return failureJson(t);
        }
    }

    /** Builds the standard failure document. */
    private static String failureJson(Throwable t) {
        try {
            JSONObject out = new JSONObject();
            out.put("ok", false);
            out.put("error", t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()));
            return out.toString();
        } catch (Throwable ignored) {
            return "{\"ok\":false}";
        }
    }

    /**
     * Resolves the library path when the caller did not pass one.
     *
     * <p>The launcher extracts the game libraries to
     * {@code filesDir/minecraft_libs/<profile>/<arm64|arm>/libminecraftpe.so}, so that tree is the
     * first place to look; {@code ApplicationInfo.nativeLibraryDir} is honoured too because
     * {@code MinecraftLauncher} points it at the same directory.
     */
    private String resolveLibPath(String libPath) {
        if (libPath != null && !libPath.trim().isEmpty()) {
            return libPath.trim();
        }
        Activity activity = peekActivity();
        if (activity == null) {
            return null;
        }
        try {
            ApplicationInfo info = activity.getApplicationInfo();
            if (info != null && info.nativeLibraryDir != null) {
                File candidate = new File(info.nativeLibraryDir, "libminecraftpe.so");
                if (candidate.isFile()) {
                    return candidate.getAbsolutePath();
                }
            }
        } catch (Throwable ignored) {
            // Fall through to the files dir walk.
        }
        File libsRoot = new File(activity.getFilesDir(), "minecraft_libs");
        File found = findDeepest(libsRoot, "libminecraftpe.so", 3);
        return found == null ? null : found.getAbsolutePath();
    }

    /** Breadth first, depth limited search for a file name below {@code root}. */
    private static File findDeepest(File root, String name, int maxDepth) {
        if (root == null || !root.isDirectory()) {
            return null;
        }
        List<File> level = new ArrayList<>();
        level.add(root);
        for (int depth = 0; depth < maxDepth && !level.isEmpty(); depth++) {
            List<File> next = new ArrayList<>();
            for (File dir : level) {
                File[] children = dir.listFiles();
                if (children == null) {
                    continue;
                }
                for (File child : children) {
                    if (child.isDirectory()) {
                        next.add(child);
                    } else if (name.equals(child.getName()) && child.isFile()) {
                        return child;
                    }
                }
            }
            level = next;
        }
        return null;
    }

    // ------------------------------------------------------------------- utils

    /** A piece of work that must run on the main thread. */
    private interface UiCall<T> {
        T run();
    }

    /**
     * Runs {@code call} on the main thread and waits at most {@code timeoutMs}.
     *
     * <p>Returns {@code null} on timeout, interruption or when the main thread rejects the post.
     */
    private static <T> T onUi(final UiCall<T> call, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return call.run();
            } catch (Throwable t) {
                Log.w(TAG, "main thread call failed", t);
                return null;
            }
        }
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        boolean posted = MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    result.set(call.run());
                } catch (Throwable t) {
                    error.set(t);
                } finally {
                    latch.countDown();
                }
            }
        });
        if (!posted) {
            return null;
        }
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "main thread call timed out after " + timeoutMs + " ms");
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        Throwable failure = error.get();
        if (failure != null) {
            Log.w(TAG, "main thread call failed", failure);
            return null;
        }
        return result.get();
    }

    /** Waits for a latch without ever throwing. */
    private static boolean awaitLatch(CountDownLatch latch, long timeoutMs) {
        try {
            return latch.await(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Closes a reader without throwing. */
    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Throwable ignored) {
            // Nothing actionable.
        }
    }
}
