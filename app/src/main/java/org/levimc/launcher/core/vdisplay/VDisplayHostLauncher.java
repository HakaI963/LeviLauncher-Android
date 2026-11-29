/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdisplay;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Parcel;
import android.util.Log;

import org.levimc.launcher.core.minecraft.MinecraftLoadingActivity;

import java.io.File;
import java.io.FileOutputStream;

/**
 * Starts the game activity on a virtual display, with a working fallback chain.
 *
 * <p>Why this class exists: on several vendor ROMs (MIUI/HyperOS included) an app is <em>not</em>
 * allowed to start its own activity on a virtual display created by a privileged helper — the
 * system answers with {@code Permission Denial: starting Intent ... with launchDisplayId=N}, and
 * the whole launch fails even though the display itself exists. The reference project solved this
 * the same way: the display owner (shell/root) performs the {@code am start --display} itself.
 *
 * <p>Because {@code am} cannot carry Parcelable extras, the real launch intent is marshalled to a
 * private file first; {@link MinecraftLoadingActivity} picks it up and restores the original
 * extras. Every step degrades: if the privileged launch is unavailable, we try a plain
 * {@link ActivityOptions#setLaunchDisplayId} start, and the caller falls back to a normal
 * fullscreen launch if that fails too.
 */
public final class VDisplayHostLauncher {

    private static final String TAG = "VDisplayHostLauncher";

    /** Extra understood by {@link MinecraftLoadingActivity}: marshalled launch intent to restore. */
    public static final String EXTRA_LAUNCH_FILE = "levi.vdisplay.launch_file";

    private VDisplayHostLauncher() {
    }

    /**
     * Tries to start {@code launchIntent} on {@code displayId}.
     *
     * @return {@code null} when the activity was started, otherwise a short error code the caller
     *         can log and surface; the caller must then launch normally instead.
     */
    public static String launch(Activity host, Intent launchIntent, int displayId) {
        if (host == null || launchIntent == null || displayId <= 0) {
            return "INVALID_ARGUMENTS";
        }
        // Preferred: start it ourselves on the display we own. This keeps the launch inside the
        // normal intent flow (extras, trace, prepared runtime), which the privileged `am start`
        // route cannot carry perfectly.
        String direct = launchWithOptions(host, launchIntent, displayId);
        if (direct == null) {
            Log.i(TAG, "hosted game started with ActivityOptions");
            return null;
        }
        Log.w(TAG, "direct launch refused (" + direct + "), trying the privileged launcher");
        String privileged = launchThroughRoot(host.getApplicationContext(), launchIntent, displayId);
        if (privileged == null) {
            Log.i(TAG, "hosted game started through the privileged launcher");
            return null;
        }
        Log.w(TAG, "privileged launch unavailable: " + privileged);
        return direct;
    }

    /**
     * Root-only variant for callers that have no Activity (a service): the privileged launcher
     * starts the game itself, so no Activity is needed.
     */
    public static String launch(Context context, Intent launchIntent, int displayId, String unusedTag) {
        if (context == null || launchIntent == null || displayId <= 0) {
            return "INVALID_ARGUMENTS";
        }
        return launchThroughRoot(context, launchIntent, displayId);
    }

    /**
     * Root path: {@code am start --display N -n <activity> --es launch_file <path>}.
     * Returns null on success, or an error code.
     */
    private static String launchThroughRoot(Context context, Intent launchIntent, int displayId) {
        if (!RootShell.rootLikely()) {
            return "ROOT_UNAVAILABLE";
        }
        File intentFile = new File(context.getCacheDir(), "vdisplay-launch.intent");
        try {
            writeMarshalled(launchIntent, intentFile);
        } catch (Throwable failure) {
            Log.w(TAG, "could not write the launch intent", failure);
            return "INTENT_WRITE_FAILED";
        }
        ComponentName component = new ComponentName(context, MinecraftLoadingActivity.class);
        // The reference launcher starts hosted apps with these flags:
        // NEW_TASK | MULTIPLE_TASK | RESET_TASK_IF_NEEDED | EXCLUDE_FROM_RECENTS.
        // Without MULTIPLE_TASK the new activity joins the launcher's existing task, the window
        // manager keeps it on the phone display and the virtual display stays black.
        String command = "am start --display " + displayId
                + " -f 0x18800000"
                + " -n " + component.flattenToShortString()
                + " --es " + EXTRA_LAUNCH_FILE + " " + intentFile.getAbsolutePath();
        String output = RootShell.run(command, 20000);
        boolean ok = output != null
                && !output.contains("Error")
                && !output.contains("Exception")
                && !output.contains("does not exist")
                && !output.contains("Permission Denial");
        if (!ok) {
            Log.w(TAG, "am start output: " + output);
            //noinspection ResultOfMethodCallIgnored
            intentFile.delete();
            return "ROOT_LAUNCH_REJECTED";
        }
        return null;
    }

    /** Fallback: startActivity with ActivityOptions; denied on ROMs that police display ids. */
    private static String launchWithOptions(Activity host, Intent launchIntent, int displayId) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return "DISPLAY_ID_UNSUPPORTED";
        }
        try {
            ActivityOptions options = ActivityOptions.makeBasic();
            options.setLaunchDisplayId(displayId);
            host.startActivity(launchIntent, options.toBundle());
            return null;
        } catch (Throwable failure) {
            Log.w(TAG, "setLaunchDisplayId start refused", failure);
            return "LAUNCH_DENIED";
        }
    }

    private static void writeMarshalled(Intent intent, File file) throws Exception {
        Parcel parcel = Parcel.obtain();
        try {
            intent.writeToParcel(parcel, 0);
            byte[] bytes = parcel.marshall();
            //noinspection ResultOfMethodCallIgnored
            file.getParentFile().mkdirs();
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(bytes);
                out.flush();
            } finally {
                out.close();
            }
            // The privileged launcher runs as root/shell, so the file must be readable by others.
            //noinspection ResultOfMethodCallIgnored
            file.setReadable(true, false);
        } finally {
            parcel.recycle();
        }
    }
}
