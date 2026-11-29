/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.ui.activities;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;
import org.levimc.launcher.R;
import org.levimc.launcher.core.vdisplay.VDisplayHostLauncher;
import org.levimc.launcher.core.vdisplay.VDisplaySettingsBinder;
import org.levimc.launcher.core.vdscreen.VScreenClient;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Display page, and the only place a virtual display is shown.
 *
 * <p>Architecture copied from the reference project: a privileged helper (our own code started as
 * root through {@code app_process}) owns a {@code VirtualDisplay}, reads its frames through an
 * {@code ImageReader} and injects input. This activity only shows those frames in a fixed small
 * window and forwards touches; it never draws a second surface of its own.
 *
 * <p>When the helper cannot start (no root), or the game never appears on the display, the game is
 * launched the normal way instead, so the window can never leave the user with nothing.
 */
public class VDisplayActivity extends BaseActivity {

    public static final String EXTRA_AUTOSTART = "levi.vdisplay.autostart";
    public static final String EXTRA_LAUNCH_INTENT = "levi.vdisplay.launch_intent";

    private static final String TAG = "VDisplayActivity";
    private static final long FRAME_INTERVAL_MS = 200L;
    private static final int DISPLAY_WIDTH = 960;
    private static final int DISPLAY_HEIGHT = 540;
    private static final int DISPLAY_DPI = 240;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean polling = new AtomicBoolean(false);
    private VScreenClient client;
    private ImageView preview;
    private TextView status;
    private boolean started;
    private boolean frameSeen;
    private int displayWidth = DISPLAY_WIDTH;
    private int displayHeight = DISPLAY_HEIGHT;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_vdisplay);
        View card = findViewById(R.id.vdisplay_card);
        if (card != null) {
            VDisplaySettingsBinder.bind(this, card);
        }
        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_AUTOSTART, false)) {
            startHostedGame();
        }
    }

    /** Creates the privileged display, launches the game on it and starts the preview. */
    private void startHostedGame() {
        if (started) return;
        started = true;
        FrameLayout stage = findViewById(R.id.vdisplay_stage);
        if (stage == null) return;
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackgroundColor(0xFF000000);
        stage.removeAllViews();
        stage.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        stage.setVisibility(View.VISIBLE);
        preview.setOnTouchListener(this::onPreviewTouch);
        status = findViewById(R.id.vdisplay_status);

        final Intent launchIntent = getIntent().getParcelableExtra(EXTRA_LAUNCH_INTENT);
        client = new VScreenClient(getApplicationContext());
        new Thread(() -> {
            if (!client.start()) {
                main.post(() -> failed(launchIntent, "root unavailable"));
                return;
            }
            JSONObject created = client.create(DISPLAY_WIDTH, DISPLAY_HEIGHT, DISPLAY_DPI, 0);
            if (created == null || !created.optBoolean("ok")) {
                String code = created == null ? "no reply from the helper" : created.optString("code", "create failed");
                main.post(() -> failed(launchIntent, code));
                return;
            }
            displayWidth = created.optInt("width", DISPLAY_WIDTH);
            displayHeight = created.optInt("height", DISPLAY_HEIGHT);
            int displayId = created.optInt("displayId", 0);
            String error = VDisplayHostLauncher.launch(this, launchIntent, displayId);
            if (error != null) {
                main.post(() -> failed(launchIntent, error));
                return;
            }
            main.post(this::startPolling);
            main.postDelayed(() -> {
                if (!frameSeen) {
                    Log.w(TAG, "no frames after launch");
                }
            }, 15000L);
        }, "vdscreen-launch").start();
    }

    private void startPolling() {
        if (polling.getAndSet(true)) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!polling.get()) return;
                final VScreenClient active = client;
                if (active == null || !active.isRunning()) {
                    polling.set(false);
                    return;
                }
                new Thread(() -> {
                    JSONObject frame = active.observe();
                    if (frame != null) {
                        applyFrame(frame);
                    } else if (status != null) {
                        main.post(() -> status.setText(getString(R.string.vdisplay_status_error, "waiting for the game")));
                    }
                }, "vdscreen-frame").start();
                main.postDelayed(this, FRAME_INTERVAL_MS);
            }
        });
    }

    private void applyFrame(JSONObject frame) {
        try {
            String image = frame.optString("image");
            if (image == null || image.isEmpty()) return;
            byte[] bytes = Base64.decode(image, Base64.NO_WRAP);
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) return;
            displayWidth = frame.optInt("width", bitmap.getWidth());
            displayHeight = frame.optInt("height", bitmap.getHeight());
            frameSeen = true;
            main.post(() -> {
                if (preview != null) preview.setImageBitmap(bitmap);
                if (status != null) status.setText(getString(R.string.vdisplay_status_running,
                        client == null ? 0 : client.currentDisplayId(), displayWidth, displayHeight));
            });
        } catch (Throwable error) {
            Log.w(TAG, "bad frame", error);
        }
    }

    /** Forwards a touch on the preview to the virtual display, in display coordinates. */
    private boolean onPreviewTouch(View view, MotionEvent event) {
        if (client == null || preview == null) return false;
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            float scale = Math.min(view.getWidth() / (float) displayWidth, view.getHeight() / (float) displayHeight);
            float offsetX = (view.getWidth() - displayWidth * scale) / 2f;
            float offsetY = (view.getHeight() - displayHeight * scale) / 2f;
            int x = Math.round((event.getX() - offsetX) / scale);
            int y = Math.round((event.getY() - offsetY) / scale);
            x = Math.max(0, Math.min(displayWidth - 1, x));
            y = Math.max(0, Math.min(displayHeight - 1, y));
            client.tap(x, y);
        }
        return true;
    }

    /** No privileged display: play the game the normal way instead of showing a black window. */
    private void failed(Intent launchIntent, String reason) {
        Log.w(TAG, "virtual display unavailable: " + reason);
        stopHelper();
        if (launchIntent != null) {
            try {
                startActivity(launchIntent);
            } catch (Throwable error) {
                Log.w(TAG, "fallback launch failed", error);
            }
        }
        if (status != null) {
            status.setText(getString(R.string.vdisplay_status_error, reason));
        }
    }

    private void stopHelper() {
        polling.set(false);
        final VScreenClient active = client;
        client = null;
        if (active != null) {
            new Thread(() -> {
                active.stop();
                active.shutdown();
            }, "vdscreen-stop").start();
        }
    }

    @Override
    protected void onDestroy() {
        stopHelper();
        super.onDestroy();
    }
}
