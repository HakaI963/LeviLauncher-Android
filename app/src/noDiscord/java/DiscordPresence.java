package org.levimc.launcher.core.discord;

import android.app.Application;

/**
 * No-op replacement for the Discord Rich Presence integration.
 *
 * <p>This file is only compiled when Gradle is invoked with {@code -Plevi.noDiscord=true}
 * (see {@code app/build.gradle}). In that mode the real {@code DiscordPresence} and the
 * compile dependency on {@code libs/discord_partner_sdk.aar} are removed from the build,
 * so the launcher compiles on machines and CI runners that cannot obtain the private
 * Discord Social SDK AAR.
 *
 * <p>The four static methods mirror the real implementation exactly, so
 * {@code Application.kt} ({@code initialize}), {@code MinecraftProcessRestarter.kt}
 * ({@code shutdown}) and {@code SettingsActivity} ({@code isConfigured}, {@code refresh})
 * compile and behave sanely: the Rich Presence switch in Settings is disabled because
 * {@link #isConfigured()} is always {@code false}, and nothing is ever sent to Discord.
 */
public final class DiscordPresence {

    private DiscordPresence() {
    }

    /** No-op: there is no client to initialise in this build variant. */
    public static void initialize(Application application) {
    }

    /** Always {@code false}: this build has no Discord SDK, so the feature stays off. */
    public static boolean isConfigured() {
        return false;
    }

    /** No-op: the stored preference is simply not applied. */
    public static void refresh() {
    }

    /** No-op: nothing was started, so nothing has to be torn down. */
    public static void shutdown() {
    }
}
