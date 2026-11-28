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
import org.levimc.launcher.ui.widget.SegmentedControl;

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
        SegmentedControl tabs = root.findViewById(R.id.vdisplay_mode_tabs);
        MaterialButton launch = root.findViewById(R.id.vdisplay_launch_action);
        TextView status = root.findViewById(R.id.vdisplay_status);
        TextView rootStatus = root.findViewById(R.id.vdisplay_root_status);

        if (tabs != null) {
            tabs.setItems(
                    activity.getString(R.string.vdisplay_mode_fullscreen),
                    activity.getString(R.string.vdisplay_mode_window),
                    activity.getString(R.string.vdisplay_mode_floating));
        }

        Runnable refresh = () -> refresh(activity, manager, toggle, tabs, launch, status, rootStatus);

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

        if (tabs != null) {
            tabs.setOnSegmentSelectedListener(index -> {
                VirtualDisplayManager.Mode next;
                switch (index) {
                    case 0:
                        next = VirtualDisplayManager.Mode.FULLSCREEN;
                        break;
                    case 2:
                        next = VirtualDisplayManager.Mode.FLOATING;
                        break;
                    case 1:
                    default:
                        next = VirtualDisplayManager.Mode.WINDOW;
                        break;
                }
                if (next == VirtualDisplayManager.Mode.FLOATING && !manager.canDrawOverlays()) {
                    Toast.makeText(activity, R.string.vdisplay_overlay_permission_hint, Toast.LENGTH_LONG).show();
                    requestOverlayPermission(activity);
                }
                manager.setMode(next);
                refresh.run();
            });
        }

        if (launch != null) {
            launch.setOnClickListener(view -> {
                if (manager.isGameHosted()) {
                    manager.stopGame();
                } else if (!manager.isSupported()) {
                    Toast.makeText(activity, R.string.vdisplay_unsupported, Toast.LENGTH_LONG).show();
                } else if (!manager.startHostedGame()) {
                    String error = manager.getLastError();
                    Toast.makeText(activity,
                            activity.getString(R.string.vdisplay_launch_failed,
                                    error == null ? activity.getString(R.string.vdisplay_error_unknown) : error),
                            Toast.LENGTH_LONG).show();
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
                                SegmentedControl tabs, MaterialButton launch, TextView status,
                                TextView rootStatus) {
        VirtualDisplayManager.Mode mode = manager.getMode();
        if (toggle != null) {
            boolean checked = mode != VirtualDisplayManager.Mode.OFF;
            if (toggle.isChecked() != checked) toggle.setChecked(checked);
        }
        if (tabs != null) {
            int index;
            switch (mode) {
                case FULLSCREEN:
                    index = 0;
                    break;
                case FLOATING:
                    index = 2;
                    break;
                case WINDOW:
                default:
                    index = 1;
                    break;
            }
            if (tabs.getSelectedIndex() != index) tabs.setSelectedIndex(index, false);
        }
        if (launch != null) {
            launch.setText(manager.isGameHosted()
                    ? R.string.vdisplay_stop_game : R.string.vdisplay_launch_action);
            launch.setEnabled(manager.isSupported() || manager.isGameHosted());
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
