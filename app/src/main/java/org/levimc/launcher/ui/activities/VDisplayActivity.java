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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_vdisplay);
        View card = findViewById(R.id.vdisplay_card);
        if (card != null) {
            VDisplaySettingsBinder.bind(this, card);
        }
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
