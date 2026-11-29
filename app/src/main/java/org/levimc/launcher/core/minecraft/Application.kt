package org.levimc.launcher.core.minecraft

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.levimc.launcher.core.crash.CrashReporter
import org.levimc.launcher.core.discord.DiscordPresence
import org.levimc.launcher.core.packages.PackageService
import org.levimc.launcher.core.news.NewsNotificationHelper
import org.levimc.launcher.settings.FeatureSettings
import org.levimc.launcher.ui.dialogs.LogcatOverlayManager

class LauncherApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        context = applicationContext
        FeatureSettings.init(applicationContext)
        // Installs the crash handler in every process, including :game, so a game crash still
        // produces a readable log instead of a silent process death.
        CrashReporter.init(this)

        val processName = Application.getProcessName()
        if (processName.endsWith(":crash")) return

        // The launcher process owns the UI, the MCP server and the virtual-display host.
        // The game process owns the Minecraft runtime and nothing else, so it must not start
        // launcher-only services (they would be duplicated, and they are not process safe).
        // The logcat overlay must exist in the game process too: it attaches to whichever
        // activity is in front, and the game activity no longer lives in this process.
        LogcatOverlayManager.init(this)

        // PackageService is needed by the game runtime too: preparing the game files of an
        // instance happens in the :game process, and it throws "PackageService.init has not run"
        // when this is skipped there.
        PackageService.init(this)

        if (processName.endsWith(":game")) return

        NewsNotificationHelper.initialize(this)

        preferences = PreferenceManager.getDefaultSharedPreferences(this)
        DiscordPresence.initialize(this)

        // Track the :game process so a crash (or a silent kill) is visible to the launcher UI,
        // and turn those events into the "back on the home screen" experience.
        GameRuntimeState.install(this)
        GameSessionWatcher.install(this)

        // Brings the MCP endpoint back up when the user had it enabled, so an AI agent that was
        // connected before a reboot or an update reconnects by itself.
        org.levimc.launcher.mcp.McpServerManager.install(this)
    }

    companion object {
        @JvmStatic
        lateinit var context: Context
            private set

        @JvmStatic
        lateinit var preferences: SharedPreferences
            private set
    }
}
