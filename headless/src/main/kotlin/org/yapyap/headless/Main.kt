package org.yapyap.headless

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.orchestrator.NodeMode
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.wiring.OrchestratorFactory
import java.io.IOException
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds
import kotlinx.io.files.Path as IoPath

/** `yapyap-relay`: the headless relay (docs/modules/headless/plan.md §10). Settings come from the data directory's files. */
fun main(args: Array<String>) {
    val command = try {
        parseRelayArgs(args.toList())
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        System.err.println(RELAY_USAGE)
        exitProcess(2)
    }
    exitProcess(
        when (command) {
            is RelayCommand.Run -> runRelay(command)
            is RelayCommand.Control -> control(command)
        },
    )
}

private fun control(command: RelayCommand.Control): Int {
    val reply = try {
        sendControlCommand(command.paths.controlSocket, command.verb.word)
    } catch (e: IOException) {
        System.err.println("No relay is running at ${command.paths.dataDirectory} (${e.message})")
        return 1
    }
    print(reply)
    return if (reply.startsWith("error:")) 1 else 0
}

/** The longest a SIGTERM waits for the node to stop; systemd kills the process after 90 s. */
private val STOP_TIMEOUT = 30.seconds

private fun runRelay(command: RelayCommand.Run): Int {
    val exitCode = CompletableDeferred<Int>()
    val finished = CompletableDeferred<Unit>()
    // systemd's stop (SIGTERM) asks for the same stop as the `stop` verb and waits for it: the JVM halts, whatever the
    // node is doing, as soon as its hooks return.
    Runtime.getRuntime().addShutdownHook(
        Thread {
            exitCode.complete(0)
            runBlocking { withTimeoutOrNull(STOP_TIMEOUT) { finished.await() } }
        },
    )
    try {
        return runNode(command, exitCode)
    } finally {
        finished.complete(Unit)
    }
}

/** Runs the node until [exitCode] is set, by a client, a signal or a failure, and returns it. */
private fun runNode(command: RelayCommand.Run, exitCode: CompletableDeferred<Int>): Int = runBlocking {
    val factory = try {
        OrchestratorFactory(
            dataDirectory = IoPath(command.paths.dataDirectory.toString()),
            mode = NodeMode.HEADLESS_RELAY,
            keyFile = IoPath(command.paths.keyFile.toString()),
            debugLog = command.debugLog,
        )
    } catch (e: IllegalArgumentException) {
        System.err.println(e.message)
        System.err.println(RELAY_USAGE)
        return@runBlocking 2
    }
    val orchestrator = factory.create()
    val server = ControlServer(command.paths.controlSocket)
    val node = RelayNode(
        orchestrator = orchestrator,
        announce = ::println,
        onReset = server::bind,
        onStop = { exitCode.complete(0) },
        // A new process, which systemd starts after a failure.
        onFailed = { exitCode.complete(1) },
    )

    node.start()
    val failed = orchestrator.state.value as? OrchestratorState.Failed
    if (failed != null) {
        System.err.println("The relay failed to start: ${failed.cause.message}")
        return@runBlocking 1
    }
    server.bind()
    val jobs = listOf(
        launch { server.serve(node::handle) },
        launch { node.resetWhenRequired() },
        launch { node.followOnboarding() },
    )
    val code = exitCode.await()
    jobs.forEach { it.cancel() }
    server.close()
    orchestrator.stop()
    code
}
