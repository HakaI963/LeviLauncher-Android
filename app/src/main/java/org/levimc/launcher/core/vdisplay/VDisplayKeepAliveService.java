/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.levimc.launcher.R;

/**
 * Keeps LeviLauncher and its virtual display alive while the launcher is in the background.
 *
 * <p>Ported from {@code VirtualScreenForegroundService}: a foreground service with the
 * {@code specialUse} type on Android 14+, plus a renewing partial wake lock. Without this the
 * launcher process can be frozen or killed while the game keeps running on the virtual display.
 */
public final class VDisplayKeepAliveService extends Service {

    public static final String ACTION_ENSURE = "org.levimc.launcher.vdisplay.ENSURE";
    public static final String ACTION_STOP = "org.levimc.launcher.vdisplay.STOP";

    private static final String CHANNEL = "vdisplay";
    private static final int NOTIFICATION_ID = 8732;
    /** Reference project renews the CPU lock in 90 s slices so a crash cannot pin the CPU. */
    private static final long WAKE_TIMEOUT_MS = 90_000L;
    private static final long RENEW_INTERVAL_MS = 60_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private final Runnable renew = new Runnable() {
        @Override
        public void run() {
            acquireSlice();
            handler.postDelayed(this, RENEW_INTERVAL_MS);
        }
    };

    /** Stops the service without throwing when it is not running. */
    static void stop(Context context) {
        try {
            context.stopService(new Intent(context, VDisplayKeepAliveService.class));
        } catch (Throwable ignored) {
            // Service already gone.
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable failure) {
            // Missing manifest entitlement or a revoked exemption: the display still works while
            // the launcher is visible, so a refused foreground start must not crash the app.
            stopSelf();
            return;
        }
        handler.post(renew);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {
            // Notification updates are cosmetic.
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        releaseLock();
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // The reference service deliberately keeps running after the task is swiped away: the
        // virtual display belongs to the process, not to the activity task.
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ internals

    private void acquireSlice() {
        try {
            if (wakeLock == null) {
                PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
                if (power == null) return;
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Levi:vdisplay");
                wakeLock.setReferenceCounted(false);
            }
            if (wakeLock.isHeld()) wakeLock.release();
            wakeLock.acquire(WAKE_TIMEOUT_MS);
        } catch (Throwable ignored) {
            // A refused wake lock only costs performance.
        }
    }

    private void releaseLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
            // Already released.
        }
        wakeLock = null;
    }

    private void createChannel() {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager == null) return;
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL, getString(R.string.vdisplay_notification_channel),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        } catch (Throwable ignored) {
            // Channels are optional below API 26 and non-fatal everywhere.
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification_leaf)
                .setContentTitle(getString(R.string.vdisplay_notification_title))
                .setContentText(getString(R.string.vdisplay_notification_text))
                .setOngoing(true)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        PendingIntent open = openLauncherIntent();
        if (open != null) builder.setContentIntent(open);
        return builder.build();
    }

    private PendingIntent openLauncherIntent() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch == null) return null;
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            return PendingIntent.getActivity(this, 0, launch, flags);
        } catch (Throwable failure) {
            return null;
        }
    }
}
