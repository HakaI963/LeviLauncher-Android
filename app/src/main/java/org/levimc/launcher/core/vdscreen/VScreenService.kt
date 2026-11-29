/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdscreen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the virtual display for as long as the user wants it.
 *
 * <p>This mirrors the reference project, where a foreground service keeps the display alive and the
 * UI only shows its frames. Keeping the engine in the page was wrong: switching to another tab
 * destroyed the activity, closed the display and the window came back black and empty.
 */
class VScreenService : Service() {

    /** Receives frames and status changes; implemented by the Display page. */
    interface Listener {
        fun onFrame(bitmap: Bitmap, width: Int, height: Int)
        fun onStatus(state: String, code: String?)
    }

    companion object {
        private const val TAG = "VScreenService"
        private const val CHANNEL_ID = "vdscreen"
        private const val NOTIFICATION_ID = 0x4D43
        private const val FRAME_INTERVAL_MS = 180L
        const val EXTRA_LAUNCH_INTENT = "levi.vdscreen.launch_intent"
        const val EXTRA_WIDTH = "levi.vdscreen.width"
        const val EXTRA_HEIGHT = "levi.vdscreen.height"
        const val EXTRA_DPI = "levi.vdscreen.dpi"

        /** Shared with the Display page; the page never owns the engine. */
        @JvmStatic
        val listeners: CopyOnWriteArrayList<Listener> = CopyOnWriteArrayList()

        @JvmStatic
        fun addListener(listener: Listener) {
            listeners.add(listener)
        }

        @JvmStatic
        fun removeListener(listener: Listener) {
            listeners.remove(listener)
        }

        @Volatile
        private var runningClient: VScreenClient? = null

        @Volatile
        var lastFrame: Bitmap? = null
            private set

        @Volatile
        var lastWidth: Int = 0
            private set

        @Volatile
        var lastHeight: Int = 0
            private set

        @Volatile
        var state: String = "idle"
            private set

        @Volatile
        var errorCode: String? = null
            private set

        @JvmStatic
        fun start(context: Context, launchIntent: Intent?, width: Int, height: Int, dpi: Int) {
            val intent = Intent(context, VScreenService::class.java).apply {
                if (launchIntent != null) putExtra(EXTRA_LAUNCH_INTENT, launchIntent)
                putExtra(EXTRA_WIDTH, width)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_DPI, dpi)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Forwards a tap to the running display; no-op when nothing is running. */
        @JvmStatic
        fun tap(x: Int, y: Int) {
            runningClient?.tap(x, y)
        }

        /** Latest captured frame, for a page that re-attaches. */
        @JvmStatic
        fun currentFrame(): Bitmap? = lastFrame

        @JvmStatic
        fun currentWidth(): Int = lastWidth

        @JvmStatic
        fun currentHeight(): Int = lastHeight

        @JvmStatic
        fun currentError(): String? = errorCode

        @JvmStatic
        fun stop(context: Context) {
            context.stopService(Intent(context, VScreenService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val polling = AtomicBoolean(false)
    private var client: VScreenClient? = null
    private var displayWidth = 0
    private var displayHeight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        if (polling.get()) return START_STICKY
        val width = intent.getIntExtra(EXTRA_WIDTH, 960)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 540)
        val dpi = intent.getIntExtra(EXTRA_DPI, 240)
        @Suppress("DEPRECATION")
        val launchIntent = intent.getParcelableExtra(EXTRA_LAUNCH_INTENT) as? Intent
        polling.set(true)
        Thread({ boot(width, height, dpi, launchIntent) }, "vdscreen-boot").start()
        return START_STICKY
    }

    /** Creates the display, launches the game on it, then streams frames. */
    private fun boot(width: Int, height: Int, dpi: Int, launchIntent: Intent?) {
        val engine = VScreenClient(applicationContext)
        client = engine
        runningClient = engine
        publish("starting", null)
        if (!engine.start()) {
            publish("failed", "NO_ROOT")
            return
        }
        val created = engine.create(width, height, dpi, 0)
        if (created == null || !created.optBoolean("ok")) {
            publish("failed", created?.optString("code") ?: "DISPLAY_CREATE_FAILED")
            return
        }
        displayWidth = created.optInt("width", width)
        displayHeight = created.optInt("height", height)
        val displayId = created.optInt("displayId", 0)
        val error = if (launchIntent != null) {
            org.levimc.launcher.core.vdisplay.VDisplayHostLauncher.launch(
                null, launchIntent, displayId,
                org.levimc.launcher.core.vdscreen.VScreenService::class.java.name,
            )
        } else null
        if (error != null) {
            publish("failed", error)
            return
        }
        publish("running", null)
        main.post(frameLoop)
    }

    private val frameLoop = object : Runnable {
        override fun run() {
            if (!polling.get()) return
            val engine = client
            if (engine == null || !engine.isRunning()) {
                publish("stopped", null)
                return
            }
            Thread({
                val frame = engine.observe()
                if (frame != null) {
                    try {
                        val bytes = Base64.decode(frame.optString("image"), Base64.NO_WRAP)
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        if (bitmap != null) {
                            lastFrame = bitmap
                            getSharedPreferences("vdscreen", MODE_PRIVATE).edit()
                                .putBoolean("frames_ok", true).apply()
                            lastWidth = frame.optInt("width", bitmap.width)
                            lastHeight = frame.optInt("height", bitmap.height)
                            state = "running"
                            main.post {
                                for (listener in listeners) {
                                    runCatching { listener.onFrame(bitmap, lastWidth, lastHeight) }
                                }
                            }
                        }
                    } catch (failure: Throwable) {
                        Log.w(TAG, "bad frame", failure)
                    }
                } else if (errorCode == null) {
                    errorCode = engine.lastErrorCode()
                    if (errorCode != null) publish(state, errorCode)
                }
            }, "vdscreen-frame").start()
            main.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private fun publish(newState: String, code: String?) {
        state = newState
        errorCode = code
        main.post {
            for (listener in listeners) {
                runCatching { listener.onStatus(newState, code) }
            }
        }
    }

    override fun onDestroy() {
        polling.set(false)
        main.removeCallbacksAndMessages(null)
        val engine = client
        client = null
        runningClient = null
        if (engine != null) {
            Thread({
                engine.stop()
                engine.shutdown()
            }, "vdscreen-park").start()
        }
        listeners.clear()
        lastFrame = null
        state = "idle"
        super.onDestroy()
    }

    private fun startForegroundServiceCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = getSystemService(NotificationManager::class.java)
                if (manager != null && manager.getNotificationChannel(CHANNEL_ID) == null) {
                    manager.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "Virtual display", NotificationManager.IMPORTANCE_LOW),
                    )
                }
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notification = builder
                .setContentTitle(getString(org.levimc.launcher.R.string.app_name))
                .setContentText("Virtual display running")
                .setSmallIcon(org.levimc.launcher.R.mipmap.ic_launcher)
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION_ID, notification)
        } catch (failure: Throwable) {
            Log.w(TAG, "could not start as a foreground service", failure)
        }
    }
}
