package org.yapyap.testnet

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import org.yapyap.orchestrator.NodeMode
import org.yapyap.wiring.OrchestratorFactory
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/** The port of the node's commands, on the container's loopback only. */
private const val COMMAND_PORT = 8080

/** The longest the desktop app waits for its node to stop when it is closed (`SHUTDOWN_TIMEOUT` in composeApp). */
private val SHUTDOWN_TIMEOUT = 20.seconds

/**
 * A desktop device without its GUI (docs/modules/testnet.md): the core as the desktop app builds it, driven by HTTP commands.
 * SIGTERM closes it as closing the app's window does.
 */
fun main() {
    val orchestrator = OrchestratorFactory(
        dataDirectory = Path("/device/data"),
        mode = NodeMode.FULL_CLIENT,
        keyFile = Path("/device/keyring"),
        debugLog = true,
    ).create()
    Runtime.getRuntime().addShutdownHook(
        Thread { runBlocking { withTimeoutOrNull(SHUTDOWN_TIMEOUT) { orchestrator.stop() } } },
    )
    runBlocking { orchestrator.start() }

    val commands = TestNodeCommands(orchestrator)
    val videoCommands = VideoCommands(orchestrator)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", COMMAND_PORT), 0)
    server.executor = Executors.newCachedThreadPool()
    server.createContext("/") { exchange -> exchange.use { answer(it, commands, videoCommands) } }
    server.start()
}

private fun answer(exchange: HttpExchange, commands: TestNodeCommands, videoCommands: VideoCommands) {
    val command = exchange.requestURI.path.removePrefix("/")
    val body = exchange.requestBody.readBytes().decodeToString()
    val (status, reply) = try {
        200 to runBlocking { videoCommands.run(command, body.lines()) ?: commands.run(command, body) }
    } catch (e: Throwable) {
        // Also what is no Exception, such as a native library that does not load.
        500 to "$command failed: ${e.stackTraceToString()}"
    }
    val bytes = reply.encodeToByteArray()
    exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
}
