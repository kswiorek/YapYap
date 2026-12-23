package org.yapyap.testnet

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.protocol.RoomId
import org.yapyap.wiring.OrchestratorFactory
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/** The port of the node's commands, on the container's loopback only. */
private const val COMMAND_PORT = 8080

/** The longest the desktop app waits for its node to stop when it is closed (`SHUTDOWN_TIMEOUT` in composeApp). */
private val SHUTDOWN_TIMEOUT = 20.seconds

/**
 * A desktop device without its GUI (docs/testnet.md): the core as the desktop app builds it, driven by HTTP commands.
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
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", COMMAND_PORT), 0)
    server.executor = Executors.newCachedThreadPool()
    server.createContext("/") { exchange -> exchange.use { answer(it, commands) } }
    server.start()
}

private fun answer(exchange: HttpExchange, commands: TestNodeCommands) {
    val command = exchange.requestURI.path.removePrefix("/")
    val body = exchange.requestBody.readBytes().decodeToString()
    val (status, reply) = try {
        200 to runBlocking { commands.run(command, body) }
    } catch (e: Throwable) {
        // Also what is no Exception, such as a native library that does not load.
        500 to "$command failed: ${e.stackTraceToString()}"
    }
    val bytes = reply.encodeToByteArray()
    exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
}

/** The node's commands: a name and a body of lines in, lines out. Accounts and rooms go by their names. */
private class TestNodeCommands(private val orchestrator: Orchestrator) {
    private val windows = HashMap<RoomId, RoomMessageWindow>()
    private val windowsLock = Mutex()

    suspend fun run(command: String, body: String): String {
        val lines = body.lines()
        return when (command) {
            "state" -> orchestrator.state.value.toString()
            "onboarding" -> orchestrator.onboardingState.value.toString()
            "transport" -> orchestrator.transportStatus.value.toString()
            "found" -> {
                orchestrator.completeSetup(SetupIntent.Genesis(lines.single()))
                ""
            }

            "join" -> Base64.encode(
                checkNotNull(orchestrator.completeSetup(SetupIntent.NewAccountFirstDevice(lines.single())).inviteBytes),
            )

            "sponsor" -> orchestrator.runtime().onboarding.sponsorNewcomer(Base64.decode(lines.single())).toString()
            "accounts" -> orchestrator.runtime().identity.accounts.value
                .joinToString("\n") { "${it.displayName} ${it.availability.label} ${it.devices.size}" }

            "create-room" -> createRoom(lines.first(), lines.drop(1).toSet())
            "rooms" -> orchestrator.runtime().rooms.rooms.value.joinToString("\n") { it.name }
            "send" -> send(roomNamed(lines.first()), lines.drop(1).joinToString("\n"))
            "messages" -> texts(roomNamed(lines.single())).joinToString("\n")
            else -> error("unknown command")
        }
    }

    private suspend fun createRoom(name: String, memberNames: Set<String>): String {
        val runtime = orchestrator.runtime()
        val members = runtime.identity.accounts.value.filter { it.displayName in memberNames }.map { it.accountId }.toSet()
        check(members.size == memberNames.size) { "not every one of $memberNames is known" }
        val result = runtime.rooms.createRoom(name, members)
        check(result is CreateResult.Created) { "$result" }
        return ""
    }

    private fun roomNamed(name: String): RoomId =
        checkNotNull(orchestrator.runtime().rooms.rooms.value.firstOrNull { it.name == name }) { "no room $name" }.roomId

    private suspend fun send(room: RoomId, text: String): String {
        val result = orchestrator.runtime().messaging.sendMessage(room, Message(text))
        check(result is SendMessageResult.Sent) { "$result" }
        return result.toString()
    }

    /** What the open window of [room] shows; it fills on its own after the first call, as in the app. */
    private suspend fun texts(room: RoomId): List<String> {
        val window = windowsLock.withLock { windows.getOrPut(room) { orchestrator.runtime().messaging.openRoom(room) } }
        return window.displayItems.value.filterIsInstance<MessageDisplayItem.Text>().map { it.text }
    }
}
