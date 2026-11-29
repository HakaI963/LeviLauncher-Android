/* Ported from android-virtual-screen (c) lejw0925, PolyForm Noncommercial 1.0.0 — see third_party/android-virtual-screen/LICENSE. Noncommercial use only. */
package org.levimc.launcher.core.vdscreen

import android.os.Process
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Fixed operations only; closing the socket destroys the owned display.
 *
 * <p>Transport is a loopback socket rather than stdin, because `su -c` does not hand a usable stdin
 * to the child: the helper used to exit as soon as it answered the first request.
 */
object RootDisplayCommandMain {
    @JvmStatic fun main(args: Array<String>) {
        check(Process.myUid() == 0) { "ROOT_REQUIRED" }
        val port = args.firstOrNull()?.toIntOrNull() ?: 0
        check(port in 1..65535) { "INVALID_PORT" }
        val socket = connect(port)
        val engine = PrivilegedDisplayEngine()
        val executor = Executors.newSingleThreadExecutor()
        var registration: AutoCloseable? = null
        fun reply(value: JSONObject) = synchronized(socket) {
            socket.getOutputStream().write(("VIRTUAL_SCREEN_RESULT:$value\n").toByteArray())
            socket.getOutputStream().flush()
        }
        try {
            socket.getInputStream().bufferedReader().useLines { lines -> lines.forEach { line ->
                if (line.length > 128_000) { reply(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT")); return@forEach }
                val request = runCatching { JSONObject(line) }.getOrElse { reply(JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT")); return@forEach }
                if (request.optString("action") == "cancel") { engine.cancel(); return@forEach }
                executor.execute {
                    val result = runCatching { if (request.optString("action") == "create") engine.create(request) else engine.execute(request) }
                        .getOrElse { JSONObject().put("ok", false).put("code", rootCause(it).message?.takeIf { m -> m.matches(Regex("[A-Z0-9_]+")) } ?: "ROOT_OPERATION_FAILED")
                            .put("detail", rootCause(it).javaClass.simpleName + ": " + rootCause(it).message.orEmpty().take(300)) }
                    synchronized(System.out) { }
                    reply(result)
                }
            } }
        } finally {
            engine.cancel(); executor.shutdownNow(); registration?.close(); engine.close()
            runCatching { socket.close() }
            kotlin.system.exitProcess(0)
        }
    }

    /** The app listens on loopback and passes its port; retry briefly while it starts listening. */
    private fun connect(port: Int): java.net.Socket {
        var last: Throwable? = null
        repeat(40) {
            try {
                return java.net.Socket("127.0.0.1", port)
            } catch (failure: Throwable) {
                last = failure
                Thread.sleep(50)
            }
        }
        throw IllegalStateException("CANNOT_REACH_APP", last)
    }

    internal fun rootCause(failure: Throwable): Throwable = if (failure is java.lang.reflect.InvocationTargetException) failure.targetException else failure
}
