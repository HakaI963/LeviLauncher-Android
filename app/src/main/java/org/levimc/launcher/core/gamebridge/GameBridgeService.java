package org.levimc.launcher.core.gamebridge;

import android.app.Activity;
import android.app.Service;
import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.util.Log;

/**
 * Binder service that lets the launcher process drive the running Minecraft instance.
 *
 * <p>This service only ever runs in the {@code :game} process (the manifest declares
 * {@code android:process=":game"}, {@code android:exported="false"}). The launcher binds to it with
 * {@link GameBridgeClient}; the game side feeds it with {@link #attach(Activity)} and
 * {@link #detach()}.
 *
 * <p>Lifecycle contract with the game activity:
 * <pre>
 *   MinecraftActivity.onCreate   -&gt; GameBridgeService.attach(this)
 *   MinecraftActivity.onDestroy  -&gt; GameBridgeService.detach()
 * </pre>
 * {@link #attach(Activity)} may run before anything ever bound the service, and {@link #detach()}
 * may run when the service was never created: both only touch static state, so the order of
 * {@code bindService} and {@code attach} does not matter.
 *
 * <p>The service announces {@code STARTED}/{@code FINISHED}/{@code STOPPED} through
 * {@link GameStateBroadcaster} so the launcher can tell "the player closed the game" apart from
 * "the game process died", which the client reports as {@code CRASHED}.
 */
public class GameBridgeService extends Service {

    private static final String TAG = "GameBridgeService";

    /** True between {@link #attach(Activity)} and {@link #detach()}. */
    private static volatile boolean attached;

    /** Application context kept for broadcasts that happen after the activity is gone. */
    private static volatile Context appContext;

    /**
     * Records the game activity the bridge should drive and announces {@code STARTED}.
     *
     * <p>Called by the game activity when it is created. Safe to call repeatedly; the most recent
     * activity wins. Call it on the UI thread.
     *
     * @param activity the running game activity, ignored when {@code null}
     */
    /**
     * Creates the {@code :game} process before the game activity starts.
     *
     * <p>Upstream runs the game inside the launcher process, so the activity's
     * {@code android.app.lib_name=preloader} meta-data never triggers a library load: the process
     * already exists. Now that the game has its own process, launching the activity first would
     * make the linker load {@code libpreloader.so} at process birth — before any Java initialisation
     * and before {@code ModManager} prepares the runtime — which breaks the gxcore bootstrap and
     * aborts every launch. Binding this service first creates the process without any library
     * preload, restoring upstream's order: process, then Java init, then explicit preloader load.
     */
    public static void preheat(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        if (preheatConnection != null) {
            return;
        }
        try {
            ServiceConnection connection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    // The process exists now; nothing else to do here.
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                }
            };
            Intent intent = new Intent(app, GameBridgeService.class);
            intent.setAction("org.levimc.launcher.action.GAME_PREHEAT");
            if (app.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                preheatConnection = connection;
            }
        } catch (Throwable error) {
            Log.w(TAG, "could not pre-create the game process", error);
        }
    }

    private static volatile ServiceConnection preheatConnection;

    public static void attach(Activity activity) {
        if (activity == null) {
            return;
        }
        try {
            appContext = activity.getApplicationContext();
        } catch (Throwable ignored) {
            // A detached activity still lets us store the reference below.
        }
        GameDeviceBridge.attachActivity(activity);
        attached = true;
        GameStateBroadcaster.send(activity, GameProcessEvents.STATE_STARTED);
        Log.i(TAG, "game bridge attached to " + activity.getClass().getName());
    }

    /**
     * Forgets the game activity and announces {@code FINISHED}.
     *
     * <p>Called by the game activity when it is destroyed. Afterwards every bridge method returns
     * its fast default until the next {@link #attach(Activity)}. The announcement is what tells the
     * launcher that the process ending later is not a crash.
     */
    public static void detach() {
        boolean wasAttached = attached;
        attached = false;
        GameDeviceBridge.detachActivity();
        if (wasAttached) {
            GameStateBroadcaster.send(resolveContext(), GameProcessEvents.STATE_FINISHED);
            Log.i(TAG, "game bridge detached");
        }
    }

    /** True when a game activity is currently attached to the bridge. */
    public static boolean isAttached() {
        return attached;
    }

    /** Returns the binder the launcher uses to reach the game. */
    @Override
    public IBinder onBind(Intent intent) {
        return GameBridgeBinder.get();
    }

    /** Keeps the binder valid for re-binding after the launcher unbinds temporarily. */
    @Override
    public boolean onUnbind(Intent intent) {
        return true;
    }

    /** Announces {@code STOPPED} when the service goes away without an explicit detach. */
    @Override
    public void onDestroy() {
        if (attached) {
            GameStateBroadcaster.send(this, GameProcessEvents.STATE_STOPPED);
        }
        super.onDestroy();
    }

    /** Returns the application context captured by {@link #attach(Activity)}, or {@code null}. */
    private static Context resolveContext() {
        Context context = appContext;
        if (context != null) {
            return context;
        }
        Activity activity = GameDeviceBridge.peekActivity();
        return activity == null ? null : activity.getApplicationContext();
    }
}
