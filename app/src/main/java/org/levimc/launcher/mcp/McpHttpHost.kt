package org.levimc.launcher.mcp

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Ktor CIO transport for [McpServer].
 *
 * The protocol itself is plain Java: this class only converts an HTTP call into
 * [McpServer.HttpRequest], asks the protocol layer for a [McpServer.HttpResponse] and writes it
 * back. Route handlers in Ktor are suspend functions, which Java cannot implement safely, so the
 * split keeps the coroutine plumbing here and the MCP logic compile-checked as plain Java.
 */
class McpHttpHost(
    private val server: McpServer,
    private val bindHost: String,
    private val port: Int,
) {
    private var engine: EmbeddedServer<*, *>? = null
    private var started = false

    /** Binds the listener; throws when the port is already taken or the engine fails. */
    fun start() {
        if (started) return
        // CIO binds asynchronously, so claim the endpoint first to report a busy port clearly.
        ServerSocket().use { probe ->
            probe.bind(InetSocketAddress(bindHost, port))
        }
        val created = embeddedServer(CIO, port = port, host = bindHost) { mcpModule() }
        try {
            created.start(wait = false)
            awaitAccepting()
        } catch (error: Throwable) {
            runCatching { created.stop(0L, 200L) }
            throw error
        }
        engine = created
        started = true
    }

    /**
     * The CIO connector binds asynchronously; wait until the socket really accepts a connection so
     * callers learn about a failed bind here instead of on the first MCP request.
     */
    private fun awaitAccepting() {
        val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
        val deadline = System.currentTimeMillis() + 5000L
        while (System.currentTimeMillis() < deadline) {
            try {
                java.net.Socket().use { socket ->
                    socket.connect(InetSocketAddress(probeHost, port), 250)
                }
                return
            } catch (error: Throwable) {
                try {
                    Thread.sleep(50L)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    /** Stops the listener; safe to call more than once. */
    fun stop() {
        val current = engine
        engine = null
        started = false
        if (current != null) runCatching { current.stop(100, 500) }
    }

    /** True while the listener is bound. */
    fun isStarted(): Boolean = started

    private fun Application.mcpModule() {
        routing {
            post(McpServer.PATH_MCP) { call.respondWithMcp() }
            get(McpServer.PATH_MCP) { call.respondWithMcp() }
            delete(McpServer.PATH_MCP) { call.respondWithMcp() }
            get(McpServer.PATH_HEALTH) { call.respondWithMcp() }
            get("/") { call.respondWithMcp() }
            get("/index.html") { call.respondWithMcp() }
        }
    }

    private suspend fun ApplicationCall.respondWithMcp() {
        val method = request.httpMethod.value
        val headers = request.headers.entries()
            .associate { entry -> entry.key to entry.value.joinToString(",") }
        val mcpRequest = try {
            val body = if (method == "POST") receiveText() else ""
            McpServer.HttpRequest(method, request.uri, headers, body, request.local.remoteAddress)
        } catch (error: Throwable) {
            respondText(
                """{"ok":false,"error":"cannot read the request"}""",
                ContentType.Application.Json,
                HttpStatusCode.BadRequest,
            )
            return
        }
        val result = server.handle(mcpRequest)
        result.headers.forEach { (name, value) -> response.header(name, value) }
        respondText(
            result.body,
            ContentType.parse(result.contentType),
            HttpStatusCode.fromValue(result.status),
        )
    }
}
