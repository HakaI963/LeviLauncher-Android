/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdscreen

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * App-side transport to the privileged virtual-display helper.
 *
 * <p>This is the mechanism of the reference project: the helper is our own code started as root
 * with {@code CLASSPATH=<apk> app_process /system/bin <main>}, so the display, the frame reader and
 * the input injector all run with the privileges they need. Requests and replies are one JSON
 * object per line; replies are prefixed with [RESULT_PREFIX].
 */
class VScreenClient(private val context: Context) {

    companion object {
        private const val TAG = "VScreenClient"
        private const val RESULT_PREFIX = "VIRTUAL_SCREEN_RESULT:"
        private const val MAIN_CLASS = "org.levimc.launcher.core.vdscreen.RootDisplayCommandMain"
    }

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "vdscreen-io").apply { isDaemon = true } }
    private var process: Process? = null
    private var server: java.net.ServerSocket? = null
    private var socket: java.net.Socket? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private val lock = Any()

    /** Display currently created by the helper, or 0. */
    @Volatile
    var displayId: Int = 0
        private set

    /** Handle used by later requests; empty until [create] succeeded. */
    @Volatile
    private var handleId: String = ""

    @Volatile
    private var lastCode: String? = null

    /** Code of the last failed reply, or null. */
    fun lastErrorCode(): String? = lastCode

    /** True while the helper is alive (Java-friendly accessor). */
    fun isRunning(): Boolean = socket?.isConnected == true

    /** Display id currently owned by the helper (Java-friendly accessor). */
    fun currentDisplayId(): Int = displayId

    /** Starts the helper; returns false when root is unavailable or denied. */
    fun start(): Boolean {
        if (isRunning()) return true
        return try {
            // The helper connects back to us: `su -c` does not keep the child's stdin open.
            server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
            val port = server!!.localPort
            val started = ProcessBuilder(
                "/system/bin/su", "-c",
                "CLASSPATH=" + context.applicationInfo.sourceDir + " app_process /system/bin " + MAIN_CLASS + " " + port,
            ).redirectErrorStream(true).start()
            process = started
            server!!.soTimeout = 15000
            val socket = server!!.accept()
            this.socket = socket
            writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            reader = BufferedReader(socket.getInputStream().reader(Charsets.UTF_8))
            true
        } catch (error: Throwable) {
            Log.w(TAG, "could not start the privileged display helper", error)
            stop()
            false
        }
    }

    /** Sends one request and waits for its reply. Returns null when the helper did not answer. */
    fun call(request: JSONObject, timeoutMs: Long = 20000): JSONObject? {
        synchronized(lock) {
            val out = writer ?: return null
            val input = reader ?: return null
            if (handleId.isNotEmpty() && request.optString("handleId").isEmpty()) {
                request.put("handleId", handleId)
            }
            return try {
                out.write(request.toString())
                out.write("\n")
                out.flush()
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val line = input.readLine() ?: return null
                    if (!line.startsWith(RESULT_PREFIX)) {
                        Log.d(TAG, "helper: $line")
                        continue
                    }
                    val reply = JSONObject(line.substring(RESULT_PREFIX.length))
                    lastCode = if (reply.optBoolean("ok")) null else reply.optString("code", "HELPER_ERROR")
                    Log.i(TAG, "reply: " + reply.toString().take(300))
                    reply
                }
                null
            } catch (error: Throwable) {
                Log.w(TAG, "helper request failed", error)
                null
            }
        }
    }

    /** Creates a virtual display and remembers its handle and display id. */
    fun create(width: Int, height: Int, density: Int, rotation: Int = 0): JSONObject? {
        val request = JSONObject()
            .put("action", "create")
            .put("width", width)
            .put("height", height)
            .put("density", density)
            .put("rotation", rotation)
            .put("allowScreenOff", false)
            .put("idleTimeoutMinutes", 0)
        val reply = call(request) ?: return null
        if (!reply.optBoolean("ok")) return reply
        handleId = reply.optString("handleId")
        displayId = reply.optInt("displayId", reply.optInt("display", 0))
        return reply
    }

    /** One JPEG frame of the virtual display, base64 encoded, plus its geometry. */
    fun observe(): JSONObject? {
        val reply = call(JSONObject().put("action", "observe"), 8000) ?: return null
        return if (reply.optBoolean("ok")) reply else null
    }

    fun tap(x: Int, y: Int) {
        io.execute { call(JSONObject().put("action", "tap").put("x", x).put("y", y), 6000) }
    }

    fun swipe(points: List<IntArray>, durationMs: Int) {
        io.execute {
            val array = org.json.JSONArray()
            for (point in points) array.put(org.json.JSONArray().put(point[0]).put(point[1]))
            call(JSONObject().put("action", "swipe").put("points", array).put("durationMs", durationMs), 8000)
        }
    }

    fun key(keyCode: Int) {
        io.execute { call(JSONObject().put("action", "key").put("keyCode", keyCode), 6000) }
    }

    /** Closes the display in the helper and shuts the helper down. */
    fun stop() {
        try {
            if (isRunning()) {
                call(JSONObject().put("action", "close"), 5000)
            }
        } catch (ignored: Throwable) {
        }
        try {
            socket?.close()
        } catch (ignored: Throwable) {
        }
        try {
            server?.close()
        } catch (ignored: Throwable) {
        }
        try {
            process?.destroy()
        } catch (ignored: Throwable) {
        }
        socket = null
        server = null
        process = null
        writer = null
        reader = null
        handleId = ""
        displayId = 0
    }

    fun shutdown() {
        io.shutdownNow()
        try {
            io.awaitTermination(2, TimeUnit.SECONDS)
        } catch (ignored: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
