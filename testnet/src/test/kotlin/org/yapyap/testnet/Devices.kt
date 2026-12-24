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

    /** The device goes on after [freeze] where it was, as after a short interruption. */
    fun unfreeze() {
        podman("unpause", container)
    }

    /** Starts a device after [freeze] as it is found in the morning: the app starts again. */
    fun restartFrozen() {
        podman("kill", container)
        start()
    }

    /** Whether the app runs; a frozen device's does. */
    val isOn: Boolean get() = podman("inspect", "--format", "{{.State.Running}}", container) == "true"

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
        "http://127.0.0.1:8080/$command", "--data-raw", lines.joinToString("\n"),
    )

    /** Waits until the node runs and others can reach it. */
    fun awaitOnline() {
        await("$name online", 180.seconds) { command("state") == "Running" && command("transport") == "Online" }
    }

    /** The room's name, or `@` and an account's name for the direct chat with it (TestNodeCommands.kt). */
    fun send(room: String, text: String) {
        command("send", room, text)
    }

    fun has(room: String, text: String): Boolean = text in messages(room)

    fun messages(room: String): List<String> = command("messages", room).lines()

    fun unread(room: String): Int = command("unread", room).toInt()

    /** The other devices in this device's call. */
    fun peersInCall(): List<CallPeer> = command("in-call").lines().filter { it.isNotEmpty() }.map { line ->
        val (account, connection, level) = line.split(' ')
        CallPeer(account, connected = connection == "CONNECTED", level = level.toFloat())
    }
}

/** Another device in a call: how loud it arrives goes from 0 to 1. */
internal data class CallPeer(val account: String, val connected: Boolean, val level: Float) {
    val audible: Boolean get() = connected && level > SILENCE

    private companion object {
        const val SILENCE = 0.005f
    }
}

/** The headless relay's released image. */
internal class Relay(name: String, container: String) : SimulatedDevice(name, container) {

    fun command(verb: String): String = podman("exec", container, "yapyap-relay", verb)

    /** The code under the QR. */
    fun invite(): String = command("invite").lines().last { it.isNotBlank() }

    fun awaitOnline() {
        await("$name online", 180.seconds) { "tor: Online" in command("status") }
    }

    /** Writes the relay's `services.toml`, as its owner does over ssh. */
    fun host(services: String) {
        podmanWithInput(
            services,
            "exec",
            "--interactive",
            container,
            "sh",
            "-c",
            "cat > /var/lib/yapyap/data/services.toml"
        )
    }

    fun heldMessages(): Int = HELD.find(command("status"))?.groupValues?.get(1)?.toInt() ?: 0

    private companion object {
        val HELD = Regex("""messages held for others: (\d+)""")
    }
}

/** The push services phones are woken through (PushServer.kt). */
internal class Pushes(private val container: String) {
    /** How many pushes came for [target], an FCM token or the last part of a UnifiedPush endpoint. */
    fun count(target: String): Int =
        podman(
            "exec",
            container,
            "curl",
            "--silent",
            "--show-error",
            "--fail-with-body",
            "--insecure",
            "https://127.0.0.1/pushes"
        )
            .lines().count { it == target }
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
