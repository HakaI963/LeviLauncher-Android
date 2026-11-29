/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.levimc.launcher.R;

/**
 * Wires the virtual display settings card ({@code R.layout.view_vdisplay_settings}).
 *
 * <p>The settings screen only has to inflate the card and call
 * {@code VDisplaySettingsBinder.bind(this, cardRoot)}; every read and write of the persisted mode
 * goes through {@link VirtualDisplayManager} and the labels refresh on live state changes.
 */
public final class VDisplaySettingsBinder {

    private VDisplaySettingsBinder() {
    }

    /** Binds the card under {@code root}; safe to call again after a configuration change. */
    public static void bind(Activity activity, View root) {
        if (activity == null || root == null) return;
        VirtualDisplayManager manager = VirtualDisplayManager.get(activity);
        manager.attachHost(activity);

        SwitchMaterial toggle = root.findViewById(R.id.switch_vdisplay);
        TextView status = root.findViewById(R.id.vdisplay_status);
        TextView rootStatus = root.findViewById(R.id.vdisplay_root_status);


        Runnable refresh = () -> refresh(activity, manager, toggle, status, rootStatus);

        if (toggle != null) {
            toggle.setOnCheckedChangeListener((button, checked) -> {
                VirtualDisplayManager.Mode current = manager.getMode();
                if (checked) {
                    manager.setMode(current.isRunning() ? current : VirtualDisplayManager.Mode.WINDOW);
                } else {
                    manager.setMode(VirtualDisplayManager.Mode.OFF);
                }
                refresh.run();
            });
        }

        if (rootStatus != null) {
            rootStatus.setClickable(true);
            rootStatus.setOnClickListener(view -> {
                if (!manager.canDrawOverlays()) {
                    requestOverlayPermission(activity);
                }
            });
        }

        VirtualDisplayManager.Listener listener = new VirtualDisplayManager.Listener() {
            @Override
            public void onVDisplayStateChanged() {
                activity.runOnUiThread(refresh);
            }

            @Override
            public void onVDisplayFrame(android.graphics.Bitmap frame) {
                // The card only shows state; frames belong to the window view.
            }
        };
        manager.addListener(listener);
        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                manager.addListener(listener);
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                manager.removeListener(listener);
            }
        });

        refresh.run();
    }

    private static void refresh(Activity activity, VirtualDisplayManager manager, SwitchMaterial toggle,
                                TextView status, TextView rootStatus) {
        VirtualDisplayManager.Mode mode = manager.getMode();
        if (toggle != null) {
            boolean checked = mode != VirtualDisplayManager.Mode.OFF;
            if (toggle.isChecked() != checked) toggle.setChecked(checked);
        }
        if (status != null) {
            String error = manager.getLastError();
            if (error != null) {
                status.setText(activity.getString(R.string.vdisplay_status_error, error));
            } else if (manager.isRunning()) {
                status.setText(activity.getString(R.string.vdisplay_status_running,
                        manager.getGameDisplayId(), manager.engine().getWidth(), manager.engine().getHeight()));
            } else {
                status.setText(R.string.vdisplay_status_idle);
            }
        }
        if (rootStatus != null) {
            boolean overlayMissing = mode == VirtualDisplayManager.Mode.FLOATING && !manager.canDrawOverlays();
            if (overlayMissing) {
                rootStatus.setText(R.string.vdisplay_overlay_permission_hint);
            } else if (manager.isRunning()) {
                rootStatus.setText(manager.isPrivileged()
                        ? R.string.vdisplay_backend_root : R.string.vdisplay_backend_local);
            } else if (manager.isRootAvailable()) {
                rootStatus.setText(R.string.vdisplay_root_available);
            } else {
                rootStatus.setText(R.string.vdisplay_root_unavailable);
            }
        }
    }

    private static void requestOverlayPermission(Activity activity) {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + activity.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Throwable ignored) {
            // No settings screen for overlays on this ROM; the hint stays visible.
        }
    }
}
