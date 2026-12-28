package org.yapyap.testnet

import org.junit.Assert.fail
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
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
        val log = readLog()
        File(directory, "$name.log").outputStream().use { log.inputStream.copyTo(it) }
        log.waitFor()
    }

    /** The lines of the log so far with [text] in them. */
    fun logLines(text: String): List<String> {
        val log = readLog()
        return log.inputStream.bufferedReader().useLines { lines -> lines.filter { text in it }.toList() }
            .also { log.waitFor() }
    }

    private fun readLog(): Process = ProcessBuilder("podman", "logs", container).redirectErrorStream(true).start()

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

    /** Waits until the app has started; it may take a while longer to say that others can reach it. */
    fun awaitRunning() {
        await("$name running", 60.seconds) { command("state") == "Running" }
    }

    /**
     * Waits until the node runs and says that others can reach it. When its first check of that hangs, the next one
     * comes only after two minutes.
     */
    fun awaitOnline() {
        await("$name online", 5.minutes) { command("state") == "Running" && command("transport") == "Online" }
    }

    /** The room's name, or `@` and an account's name for the direct chat with it (TestNodeCommands.kt). */
    fun send(room: String, text: String) {
        command("send", room, text)
    }

    fun has(room: String, text: String): Boolean = text in messages(room)

    fun messages(room: String): List<String> = command("messages", room).lines()

    fun unread(room: String): Int = command("unread", room).toInt()

    /** Makes a file of [bytes] random bytes on this device and returns its path. */
    fun makeFile(name: String, bytes: Long): String {
        val path = "/device/$name"
        podman("exec", container, "sh", "-c", "head -c $bytes /dev/urandom > $path")
        return path
    }

    fun removeFile(path: String) {
        podman("exec", container, "rm", "-f", path)
    }

    /** Sends the file at [path] and returns its id; the device keeps reading the file from there. */
    fun sendFile(room: String, path: String): String = command("send-file", room, path)

    fun file(id: String): FileOnDevice {
        val state = command("file", id)
        return FileOnDevice(state.substringBefore(' '), state.substringAfter(' ', ""))
    }

    /** Whether the room shows a message with the file [id], wherever its bytes are. */
    fun knowsFile(room: String, id: String): Boolean = id in command("files", room).lines()

    /** The checksum of the file's bytes on this device, which has to hold it. */
    fun checksum(id: String): String = checksumAt(checkNotNull(file(id).path) { "$name does not hold $id" })

    fun checksumAt(path: String): String = podman("exec", container, "sha256sum", path).substringBefore(' ')

    /**
     * Shares the screen, held to [height] and [frameRate]. Little moves on it, so it arrives as asked for; a [wild] one,
     * shared as motion, takes all the data it may, in smaller frames where it has to.
     */
    fun share(height: Int, frameRate: Int, wild: Boolean = false) {
        command("share", "$height", "$frameRate", if (wild) "MOTION" else "DETAIL")
    }

    /** Says what this device takes of each video; null for no limit. */
    fun limitReceiving(height: Int? = null, frameRate: Int? = null, kilobits: Int? = null) {
        command("receive-limit", *listOf(height, frameRate, kilobits).map { "${it ?: "none"}" }.toTypedArray())
    }

    /** Says how much all video this device sends may take together; null for no limit. */
    fun limitSending(kilobits: Int?) {
        command("send-limit", "${kilobits ?: "none"}")
    }

    /** Says what each voice may take, this device's and those it hears; null for no limit. */
    fun limitVoices(kilobits: Int?) {
        command("voice-limit", "${kilobits ?: "none"}")
    }

    /** The screen [of] somebody as it arrives here, measured for four seconds; null while none arrives. */
    fun picture(of: String): Picture? = command("picture", of).takeIf { it.isNotEmpty() }?.let { picture ->
        val (size, frameRate) = picture.split(' ')
        Picture(size.substringAfter('x').toInt(), frameRate.toDouble())
    }

    /** The kilobits a second this device receives and sends, over all its connections, measured for [time]. */
    fun traffic(time: Duration): Traffic {
        val before = trafficBytes()
        val start = TimeSource.Monotonic.markNow()
        Thread.sleep(time.inWholeMilliseconds)
        val after = trafficBytes()
        val seconds = start.elapsedNow().inWholeMilliseconds / 1000.0
        fun kilobits(from: Long, to: Long) = ((to - from) * 8 / 1000 / seconds).toInt()
        return Traffic(kilobits(before.first, after.first), kilobits(before.second, after.second))
    }

    /** What came in and went out since the container started, by its network's own counters. */
    private fun trafficBytes(): Pair<Long, Long> {
        val counters = podman("exec", container, "cat", "/proc/net/dev").lines()
            .filter { ':' in it && !it.trim().startsWith("lo:") }
            .map { line -> line.substringAfter(':').trim().split(Regex(" +")).map { it.toLong() } }
        return counters.sumOf { it[0] } to counters.sumOf { it[SENT_BYTES] }
    }

    /** The other devices in this device's call. */
    fun peersInCall(): List<CallPeer> = command("in-call").lines().filter { it.isNotEmpty() }.map { line ->
        val (account, connection, level) = line.split(' ')
        CallPeer(account, connected = connection == "CONNECTED", level = level.toFloat())
    }

    private companion object {
        /** The place of the sent bytes in a line of /proc/net/dev. */
        const val SENT_BYTES = 8
    }
}

/** A shared screen as it arrives: how high its frames are, and how many come a second. */
internal data class Picture(val height: Int, val frameRate: Double)

/** Kilobits a second. */
internal data class Traffic(val received: Int, val sent: Int)

/** A file as a device has it: the name of its state (TestNodeCommands.kt), and its place or the bytes that arrived. */
internal data class FileOnDevice(val state: String, private val detail: String) {
    val path: String? get() = detail.takeIf { state == "Available" }
    val isHere: Boolean get() = path != null

    /** The checked bytes from the start; null when it is not arriving. */
    val receivedBytes: Long? get() = if (state == "Receiving" || state == "Stalled") detail.toLong() else null

    override fun toString(): String = "$state $detail".trim()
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
