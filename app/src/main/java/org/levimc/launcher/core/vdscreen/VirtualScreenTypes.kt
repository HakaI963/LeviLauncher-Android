/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdscreen

/** Display parameters of one virtual screen; ported unchanged from the reference project. */
data class VirtualScreenConfig(
    val width: Int = 1280,
    val height: Int = 720,
    val density: Int = 240,
    val rotation: Int = 0,
    val allowScreenOff: Boolean = false,
    val idleTimeoutMinutes: Int = 20,
) {
    init {
        require(width in 320..4096) { "INVALID_WIDTH" }
        require(height in 480..4096) { "INVALID_HEIGHT" }
        require(density in 120..640) { "INVALID_DENSITY" }
        require(rotation in 0..3) { "INVALID_ROTATION" }
        require(idleTimeoutMinutes in 0..240) { "INVALID_IDLE_TIMEOUT" }
    }
}

/** A created virtual screen: its id and the display the system assigned. */
data class VirtualScreenHandle(
    val id: String,
    val displayId: Int,
    val config: VirtualScreenConfig,
)
