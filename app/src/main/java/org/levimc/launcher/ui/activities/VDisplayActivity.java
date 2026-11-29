/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.ui.activities;

import android.os.Bundle;
import android.view.View;

import org.levimc.launcher.R;
import org.levimc.launcher.core.vdisplay.VDisplaySettingsBinder;

/**
 * The virtual-display screen, reachable from the "Display" entry next to Settings in the top bar.
 *
 * <p>It hosts the same card the settings page used to embed, so all virtual-display controls live
 * in one place and the rest of the UI is exactly upstream's.
 */
public class VDisplayActivity extends BaseActivity {

    /** Set by the launcher when Play is pressed in "small window" mode. */
    public static final String EXTRA_AUTOSTART = "levi.vdisplay.autostart";
    public static final String EXTRA_LAUNCH_INTENT = "levi.vdisplay.launch_intent";

    private boolean started;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_vdisplay);
        View card = findViewById(R.id.vdisplay_card);
        if (card != null) {
            VDisplaySettingsBinder.bind(this, card);
        }
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_AUTOSTART, false)) {
            startSmallWindow();
        }
    }

    /** Docks the running game under the presentation options, then starts it on the display. */
    private void startSmallWindow() {
        if (started) return;
        started = true;
        android.widget.FrameLayout stage = findViewById(R.id.vdisplay_stage);
        org.levimc.launcher.core.vdisplay.VirtualDisplayManager manager =
                org.levimc.launcher.core.vdisplay.VirtualDisplayManager.get(this);
        if (stage == null) return;
        android.view.View window = manager.createWindowView(this);
        if (window != null) {
            stage.removeAllViews();
            stage.addView(window, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            stage.setVisibility(android.view.View.VISIBLE);
        }
        stage.post(() -> {
            android.content.Intent launchIntent = getIntent().getParcelableExtra(EXTRA_LAUNCH_INTENT);
            int displayId = manager.prepareGameDisplay();
            String error = displayId > 0
                    ? org.levimc.launcher.core.vdisplay.VDisplayHostLauncher.launch(this, launchIntent, displayId)
                    : "NO_VIRTUAL_DISPLAY";
            if (error != null) {
                android.util.Log.w("VDisplayActivity", "small window launch failed: " + error);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        View card = findViewById(R.id.vdisplay_card);
        if (card != null) {
            // Re-bind so the status line reflects anything that changed while we were away.
            VDisplaySettingsBinder.bind(this, card);
        }
    }
}
