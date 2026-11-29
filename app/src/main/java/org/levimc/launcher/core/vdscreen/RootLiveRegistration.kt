/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdscreen

/**
 * Placeholder for the reference project's live binder channel.
 *
 * <p>This build does not hand a {@code SurfaceControl} to the helper; the helper renders the display
 * into its own {@code ImageReader} and the app polls JPEG frames instead, so no binder registration
 * is needed. Kept so the ported command entry point stays unchanged.
 */
internal class RootLiveRegistration(engine: PrivilegedDisplayEngine, request: org.json.JSONObject) : AutoCloseable {
    override fun close() {
        // Nothing to release without the live channel.
    }
}
