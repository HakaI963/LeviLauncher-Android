/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.ui.activities;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.levimc.launcher.R;
import org.levimc.launcher.core.vdisplay.VDisplaySettingsBinder;
import org.levimc.launcher.core.vdscreen.VScreenService;

/**
 * The Display page.
 *
 * <p>The privileged display itself is owned by {@link VScreenService}, exactly like the reference
 * project keeps it in a foreground service. This page only attaches to that service, renders the
 * frames it captures and forwards touches — so leaving the page (or switching tabs) no longer closes
 * the display, and coming back simply re-attaches to it.
 */
public class VDisplayActivity extends BaseActivity {

    public static final String EXTRA_AUTOSTART = "levi.vdisplay.autostart";
    public static final String EXTRA_LAUNCH_INTENT = "levi.vdisplay.launch_intent";

    private static final String TAG = "VDisplayActivity";
    private static final int DISPLAY_WIDTH = 960;
    private static final int DISPLAY_HEIGHT = 540;
    private static final int DISPLAY_DPI = 240;

    private ImageView preview;
    private TextView status;
    private VScreenService.Listener listener;
    private int displayWidth = DISPLAY_WIDTH;
    private int displayHeight = DISPLAY_HEIGHT;
    private boolean started;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_vdisplay);
        View card = findViewById(R.id.vdisplay_card);
        if (card != null) {
            VDisplaySettingsBinder.bind(this, card);
        }
        buildStage();
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_AUTOSTART, false)) {
            startHostedGame();
        } else {
            attach();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        attach();
    }

    @Override
    protected void onPause() {
        detach();
        super.onPause();
    }

    /** Creates the fixed-size window view once; frames are painted into it. */
    private void buildStage() {
        FrameLayout stage = findViewById(R.id.vdisplay_stage);
        if (stage == null) return;
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackgroundColor(0xFF000000);
        preview.setOnTouchListener(this::onPreviewTouch);
        stage.removeAllViews();
        stage.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        stage.setVisibility(VScreenService.currentFrame() != null ? View.VISIBLE : View.GONE);
        status = findViewById(R.id.vdisplay_status);
    }

    private void startHostedGame() {
        if (started) return;
        started = true;
        Intent launchIntent = getIntent() == null
                ? null : getIntent().getParcelableExtra(EXTRA_LAUNCH_INTENT);
        VScreenService.start(this, launchIntent, DISPLAY_WIDTH, DISPLAY_HEIGHT, DISPLAY_DPI);
        attach();
    }

    /** Subscribes to the service and paints whatever it already has. */
    private void attach() {
        if (preview == null) return;
        if (listener == null) {
            listener = new VScreenService.Listener() {
                @Override
                public void onFrame(Bitmap bitmap, int width, int height) {
                    displayWidth = width;
                    displayHeight = height;
                    if (preview != null) preview.setImageBitmap(bitmap);
                    androidx.fragment.app.FragmentActivity ignored = null;
                    View stage = findViewById(R.id.vdisplay_stage);
                    if (stage != null) stage.setVisibility(View.VISIBLE);
                }

                @Override
                public void onStatus(String state, String code) {
                    if (status == null) return;
                    if (code != null) {
                        status.setText(getString(R.string.vdisplay_status_error, code));
                    } else if ("running".equals(state)) {
                        status.setText(getString(R.string.vdisplay_status_running, 0, displayWidth, displayHeight));
                    }
                }
            };
            VScreenService.addListener(listener);
        }
        Bitmap frame = VScreenService.currentFrame();
        if (frame != null) {
            displayWidth = VScreenService.currentWidth();
            displayHeight = VScreenService.currentHeight();
            preview.setImageBitmap(frame);
        }
        String code = VScreenService.currentError();
        if (status != null) {
            status.setText(code != null
                    ? getString(R.string.vdisplay_status_error, code)
                    : getString(R.string.vdisplay_status_running, 0, displayWidth, displayHeight));
        }
    }

    private void detach() {
        if (listener != null) {
            VScreenService.removeListener(listener);
        }
    }

    /** Touch on the preview, mapped from view pixels to display pixels. */
    private boolean onPreviewTouch(View view, MotionEvent event) {
        if (preview == null) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            float scale = Math.min(view.getWidth() / (float) displayWidth, view.getHeight() / (float) displayHeight);
            float offsetX = (view.getWidth() - displayWidth * scale) / 2f;
            float offsetY = (view.getHeight() - displayHeight * scale) / 2f;
            int x = Math.round((event.getX() - offsetX) / scale);
            int y = Math.round((event.getY() - offsetY) / scale);
            VScreenService.tap(Math.max(0, Math.min(displayWidth - 1, x)),
                    Math.max(0, Math.min(displayHeight - 1, y)));
            Log.d(TAG, "tap " + x + "," + y);
        }
        return true;
    }

    @Override
    protected void onDestroy() {
        detach();
        super.onDestroy();
    }
}
