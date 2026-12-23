package org.yapyap.testnet

import org.junit.Assert.fail
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** One container of the sandbox. */
internal abstract class SimulatedDevice(val name: String, val container: String) {

    /** Switches the device on. */
    fun start() {
        podman("start", container)
    }

    /** Closes the app the way its user does: it may finish what a close finishes. */
    fun close() {
        podman("stop", "--time", "$CLOSE_LIMIT_SECONDS", container)
    }

    /** The app dies without a goodbye, but the system closes its connections (a crash, a killed process). */
    fun crash() {
        podman("kill", container)
    }

    /** The device goes silent with its connections open (a closed lid, a pulled cable): nobody is told. */
    fun freeze() {
        podman("pause", container)
    }

    /** Starts a device after [freeze] as it is found in the morning: the app starts again. */
    fun restartFrozen() {
        podman("kill", container)
        start()
    }

    fun saveLog(directory: File) {
        val log = ProcessBuilder("podman", "logs", container).redirectErrorStream(true).start()
        File(directory, "$name.log").outputStream().use { log.inputStream.copyTo(it) }
        log.waitFor()
    }

    private companion object {
        /** More than the node allows itself, so that podman never cuts a close short. */
        const val CLOSE_LIMIT_SECONDS = 40
    }
}

/** A desktop: the real core without the GUI, see TestNode.kt for its commands. */
internal class Desktop(name: String, container: String) : SimulatedDevice(name, container) {

    fun command(command: String, vararg lines: String): String = podman(
        "exec", container, "curl", "--silent", "--show-error", "--fail-with-body",
        "http://127.0.0.1:8080/$command", "--data-binary", lines.joinToString("\n"),
    )

    /** Waits until the node runs and others can reach it. */
    fun awaitOnline() {
        await("$name online", 180.seconds) { command("state") == "Running" && command("transport") == "Online" }
    }

    fun send(room: String, text: String) {
        command("send", room, text)
    }

    fun has(room: String, text: String): Boolean = text in command("messages", room).lines()
}

/** The headless relay's released image. */
internal class Relay(name: String, container: String) : SimulatedDevice(name, container) {

    fun command(verb: String): String = podman("exec", container, "yapyap-relay", verb)

    /** The code under the QR. */
    fun invite(): String = command("invite").lines().last { it.isNotBlank() }

    fun awaitOnline() {
        await("$name online", 180.seconds) { "tor: Online" in command("status") }
    }

    fun heldMessages(): Int = HELD.find(command("status"))?.groupValues?.get(1)?.toInt() ?: 0

    private companion object {
        val HELD = Regex("""messages held for others: (\d+)""")
    }
}

/** Polls [condition] until it holds and returns how long it took; the test fails after [timeout]. */
internal fun await(what: String, timeout: Duration, condition: () -> Boolean): Duration {
    val start = TimeSource.Monotonic.markNow()
    var lastError: Exception? = null
    while (start.elapsedNow() < timeout) {
        try {
            if (condition()) return start.elapsedNow()
            lastError = null
        } catch (e: IllegalStateException) {
            // A device that is still starting answers no command yet.
            lastError = e
        }
        Thread.sleep(POLL_MILLIS)
    }
    fail("Not within $timeout: $what${lastError?.let { " (${it.message})" }.orEmpty()}")
    error("unreachable")
}

/** Runs [tasks] at the same time and returns when all are done; the first failure is thrown. */
internal fun inParallel(vararg tasks: () -> Unit) {
    val executor = Executors.newFixedThreadPool(tasks.size)
    try {
        executor.invokeAll(tasks.map { task -> Callable { task() } }).forEach { it.get() }
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } finally {
        executor.shutdownNow()
    }
}

private const val POLL_MILLIS = 500L
