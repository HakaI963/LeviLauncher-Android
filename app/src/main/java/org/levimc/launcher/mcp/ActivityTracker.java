package org.levimc.launcher.mcp;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tracks the launcher activity that is currently in front so the UI tools can act on it.
 *
 * <p>Screenshots, the view dump and injected input must run on the main thread and need an
 * {@link Activity}, which is exactly what the MCP HTTP worker thread never has. The tracker is
 * installed once from {@link McpServerManager#install(Context)} and keeps a weak reference to
 * the last resumed activity.</p>
 */
public final class ActivityTracker {
    private static final long UI_TIMEOUT_MS = 8000L;

    private static volatile boolean installed;
    private static volatile WeakReference<Activity> current = new WeakReference<>(null);

    private ActivityTracker() {
    }

    /** Registers the lifecycle callbacks; repeated calls are ignored. */
    static void install(Context context) {
        if (installed || context == null) return;
        synchronized (ActivityTracker.class) {
            if (installed) return;
            Context app = context.getApplicationContext();
            Application application = app instanceof Application
                    ? (Application) app
                    : (Application) context;
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                    current = new WeakReference<>(activity);
                }

                @Override
                public void onActivityStarted(Activity activity) {
                    current = new WeakReference<>(activity);
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    current = new WeakReference<>(activity);
                }

                @Override
                public void onActivityPaused(Activity activity) {
                }

                @Override
                public void onActivityStopped(Activity activity) {
                }

                @Override
                public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
                }

                @Override
                public void onActivityDestroyed(Activity activity) {
                    Activity tracked = current.get();
                    if (tracked == activity) current = new WeakReference<>(null);
                }
            });
            installed = true;
        }
    }

    /** The activity in front, or the most recently created one, or {@code null}. */
    @Nullable
    public static Activity getCurrent() {
        Activity activity = current.get();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return null;
        return activity;
    }

    /** Main-thread handler, created lazily so the tracker can be used before install(). */
    public static Handler mainHandler() {
        return new Handler(Looper.getMainLooper());
    }

    /** Result of running something on the main thread. */
    public static final class UiCall<T> {
        public final T value;
        public final String error;

        UiCall(T value, String error) {
            this.value = value;
            this.error = error;
        }

        public boolean ok() {
            return error == null;
        }
    }

    /**
     * Runs {@code body} on the main thread and blocks the calling worker thread until it
     * finished or the timeout elapsed. Never call this from the main thread.
     */
    public static <T> UiCall<T> runOnMain(CompletableBody<T> body) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return new UiCall<>(body.run(), null);
            } catch (Throwable error) {
                return new UiCall<>(null, describe(error));
            }
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<String> failure = new AtomicReference<>();
        boolean posted = mainHandler().post(new Runnable() {
            @Override
            public void run() {
                try {
                    value.set(body.run());
                } catch (Throwable error) {
                    failure.set(describe(error));
                } finally {
                    latch.countDown();
                }
            }
        });
        if (!posted) return new UiCall<>(null, "the main thread is not available");
        try {
            if (!latch.await(UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                return new UiCall<>(null, "the UI did not answer within 8s");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new UiCall<>(null, "interrupted");
        }
        String error = failure.get();
        if (error != null) return new UiCall<>(null, error);
        return new UiCall<>(value.get(), null);
    }

    /** Body that produces a value and may throw. */
    public interface CompletableBody<T> {
        T run() throws Exception;
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? error.getClass().getSimpleName() : message;
    }
}
