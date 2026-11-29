/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.ui.activities;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;

import org.levimc.launcher.core.vdisplay.VDisplayHostLauncher;
import org.levimc.launcher.core.vdisplay.VirtualDisplayManager;

/**
 * Shows a Minecraft instance that is running on the launcher's virtual display.
 *
 * <p>All three presentation modes share this host, because in every mode the game renders into a
 * display the launcher owns and the launcher decides where that display is shown:
 *
 * <ul>
 *   <li>{@code FULLSCREEN} – the host fills the screen, so the game looks like a normal full
 *       screen launch, but it is still the virtual display and the launcher stays alive behind it;</li>
 *   <li>{@code WINDOW} – the host is a fixed small window on the display page;</li>
 *   <li>{@code FLOATING} – the host is a floating window over other apps.</li>
 * </ul>
 */
public class VDisplayViewerActivity extends Activity {

    private static final String TAG = "VDisplayViewer";
    private static final String EXTRA_LAUNCH_INTENT = "levi.vdisplay.launch_intent";
    private static final String EXTRA_MODE = "levi.vdisplay.mode";

    private VirtualDisplayManager manager;
    private FrameLayout stage;
    private boolean started;

    /** Builds the intent that hands a prepared Minecraft launch intent to the viewer. */
    public static Intent intentFor(Activity from, Intent launchIntent, String mode) {
        Intent intent = new Intent(from, VDisplayViewerActivity.class);
        intent.putExtra(EXTRA_LAUNCH_INTENT, launchIntent);
        intent.putExtra(EXTRA_MODE, mode);
        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        return intent;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        manager = VirtualDisplayManager.get(this);
        manager.attachHost(this);

        String modeName = getIntent().getStringExtra(EXTRA_MODE);
        VirtualDisplayManager.Mode mode = modeName == null
                ? manager.getMode() : VirtualDisplayManager.Mode.valueOf(modeName);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        stage = new FrameLayout(this);
        root.addView(stage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        if (mode == VirtualDisplayManager.Mode.FLOATING) {
            // Floating means "over other apps": the overlay is its own window, so this activity is
            // only a short-lived launcher for it.
            manager.attachOverlay(this);
            stage.post(this::startHostedGame);
            return;
        }

        View window = manager.createWindowView(this);
        if (window != null) {
            if (mode == VirtualDisplayManager.Mode.FULLSCREEN) {
                stage.addView(window, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(80), dp(720));
                int height = width * 9 / 16;
                FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(width, height, Gravity.CENTER);
                stage.addView(window, params);
            }
        } else {
            Log.w(TAG, "no window host available, the game will stay on the virtual display only");
        }

        if (mode == VirtualDisplayManager.Mode.FULLSCREEN) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            hideSystemUi();
        }

        // Layout must run once so the host's SurfaceView owns a real Surface before the display is
        // created; only then can the game be started on it.
        stage.post(this::startHostedGame);
    }

    private void startHostedGame() {
        if (started) {
            return;
        }
        started = true;
        Intent launchIntent = getIntent().getParcelableExtra(EXTRA_LAUNCH_INTENT);
        int displayId = manager.prepareGameDisplay();
        String error = displayId > 0
                ? VDisplayHostLauncher.launch(this, launchIntent, displayId)
                : "NO_VIRTUAL_DISPLAY";
        if (error == null) {
            Log.i(TAG, "game started on display " + displayId);
            return;
        }
        Log.w(TAG, "hosted launch failed (" + error + "), falling back to a normal launch");
        try {
            if (launchIntent != null) {
                startActivity(launchIntent);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "fallback launch failed", failure);
        }
        finish();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        manager.stopGame();
        manager.releaseGameDisplay();
        finish();
    }

    @Override
    protected void onDestroy() {
        manager.detachHost(this);
        super.onDestroy();
    }
}
