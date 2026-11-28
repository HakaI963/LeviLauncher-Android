package org.levimc.launcher.core.gamebridge;

import android.app.Activity;
import android.app.Service;
import android.content.Intent;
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
 *   MinecraftActivity.onCreate   -> GameBridgeService.attach(this)
 *   MinecraftActivity.onDestroy  -> GameBridgeService.detach()
 * </pre>
 * {@link #attach(Activity)} may be called before anything ever bound to the service and
 * {@link #detach()} may be called when the service was never created: both only touch static state,
 * so the order of bind and attach does not matter.
 *
 * <p>The service also announces {@code STARTED}/{@code FINISHED}/{@code STOPPED} through
 * {@link GameStateBroadcaster} so the launcher can tell "the player closed the game" apart from
 * "the game process died" (a crash).
 */
public class GameBridgeService extends Service {

    private static final String TAG = "GameBridgeService";

    /** True between {@link #attach(Activity)} and {@link #detach()}. */
    private static volatile boolean attached;

    /**
     * Records the game activity the bridge should drive and announces {@code STARTED}.
     *
     * <p>Called by the game activity when it is created. Safe to call repeatedly; the most recent
     * activity wins. Must be called on the UI thread.
     *
     * @param activity the running game activity, ignored when {@code null}
     */
    public static void attach(Activity activity) {
        if (activity == null) {
            return;
        }
        GameDeviceBridge.attachActivity(activity);
        attached = true;
        GameStateBroadcaster.send(activity, GameProcessEvents.STATE_STARTED);
        Log.i(TAG, "game bridge attached to " + activity.getClass().getName());
    }

    /**
     * Forgets the game activity and announces {@code FINISHED}.
     *
     * <p>Called by the game activity when it is destroyed. After this call every bridge method
     * returns its fast default until the next {@link #attach(Activity)}.
     */
    public static void detach() {
        boolean wasAttached = attached;
        attached = false;
        GameDeviceBridge.detachActivity();
        if (wasAttached) {
            GameStateBroadcaster.send(thisOrApplication(), GameProcessEvents.STATE_FINISHED);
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

    /**
     * Returns a context usable for broadcasts even when {@link #detach()} runs after the activity is
     * gone.
     */
    private static android.content.Context thisOrApplication() {
        Activity activity = GameDeviceBridge.peekActivity();
        if (activity != null) {
            return activity.getApplicationContext();
        }
        return null;
    }
}
