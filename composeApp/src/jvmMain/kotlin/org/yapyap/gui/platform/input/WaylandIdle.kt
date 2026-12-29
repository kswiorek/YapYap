package org.yapyap.gui.platform.input

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible
import org.yapyap.gui.session.runGuarded
import java.io.EOFException
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration

/**
 * The compositor's own idle notification (`ext_idle_notifier_v1`), which KDE, wlroots compositors and others offer.
 *
 * It speaks the Wayland wire protocol on a connection of its own to [socket]: the toolkit's connection is out of reach,
 * and the few requests need no library.
 *
 * A program that keeps the screen on, such as a playing video, counts as input. KWin doesn't notice real input
 * meanwhile, though, so whoever was idle before it started would stay idle: hence input alone is asked for as well, and
 * where the compositor can't tell that, the input [here], in this app, ends it.
 */
internal class WaylandIdle(private val socket: Path?, private val here: IdleSource) : IdleSource {
    override suspend fun available(): Boolean = socket != null && Files.exists(socket) &&
            runGuarded { connect(socket).use { it.notifier() != null } }.getOrDefault(false)

    override fun idle(after: Duration): Flow<Boolean> = flow {
        connect(checkNotNull(socket) { "no Wayland display" }).use { connection ->
            val notifier = checkNotNull(connection.notifier()) { "the compositor has no idle notifications" }
            emitAll(
                if (notifier.tellsInputAlone) idleByInputToo(connection, notifier, after)
                else combine(idle(connection, notifier, after), here.idle(after)) { idle, idleHere -> idle && idleHere },
            )
        }
    }

    private fun idle(connection: WaylandConnection, globals: IdleGlobals, after: Duration): Flow<Boolean> = flow {
        val notification = connection.notifyIdle(connection.bindNotifier(globals), after)
        // A compositor that refuses the request says so before it answers this, and then nothing was emitted.
        val accepted = connection.sync()
        while (true) {
            val event = connection.read()
            when (event.objectId) {
                accepted -> emit(false)
                notification -> emit(event.opcode == IDLED)
            }
        }
    }

    /** Idle once there was no input and nothing keeps the screen on; over with the first input. */
    private fun idleByInputToo(connection: WaylandConnection, globals: IdleGlobals, after: Duration): Flow<Boolean> = flow {
        val notifier = connection.bindNotifier(globals)
        var notification = connection.notifyIdle(notifier, after)
        val ofInput = connection.notifyIdle(notifier, after, inputAlone = true)
        val accepted = connection.sync()
        var idle = false
        var noInput = false
        while (true) {
            val event = connection.read()
            when (event.objectId) {
                accepted -> {}
                notification -> idle = event.opcode == IDLED
                ofInput -> {
                    noInput = event.opcode == IDLED
                    if (!noInput && idle) {
                        // It missed this input, and would miss that something keeps the screen on; a new one doesn't.
                        connection.dropNotification(notification)
                        notification = connection.notifyIdle(notifier, after)
                        idle = false
                    }
                }

                else -> continue
            }
            emit(idle && noInput)
        }
    }

    private suspend fun connect(path: Path): WaylandConnection = runInterruptible(Dispatchers.IO) {
        val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            channel.connect(UnixDomainSocketAddress.of(path))
        } catch (e: IOException) {
            channel.close()
            throw e
        }
        WaylandConnection(channel)
    }

    companion object {
        /** On the display of this process's session; never available outside a Wayland one. */
        fun ofSession(here: IdleSource): WaylandIdle {
            val display = System.getenv("WAYLAND_DISPLAY")?.takeIf { it.isNotEmpty() } ?: return WaylandIdle(null, here)
            val runtimeDir = System.getenv("XDG_RUNTIME_DIR")
            val socket = if (runtimeDir == null) Path.of(display).takeIf { it.isAbsolute } else Path.of(runtimeDir).resolve(display)
            return WaylandIdle(socket, here)
        }

        /** The other event is that input resumed. */
        private const val IDLED = 0
    }
}

/** An event the compositor sent: [body] follows the header, in the machine's byte order. */
private class WaylandEvent(val objectId: Int, val opcode: Int, val body: ByteBuffer)

/** The names the compositor gave the two globals an idle notification needs. */
private class IdleGlobals(val seat: Int, val notifier: Int, notifierVersion: Int) {
    /** Whether it can also tell of input whatever keeps the screen on. */
    val tellsInputAlone = notifierVersion >= 2
}

/** What notifications are asked of, once bound. */
private class IdleNotifier(val seat: Int, val id: Int)

private class WaylandConnection(private val channel: SocketChannel) : AutoCloseable {
    private var nextId = DISPLAY + 1

    /** What idle notifications need, or null when the compositor lacks it. Ask once per connection. */
    suspend fun notifier(): IdleGlobals? {
        val registry = nextId++
        request(DISPLAY, GET_REGISTRY) { putInt(registry) }
        val listed = sync()
        this.registry = registry
        var seat: Int? = null
        var notifier: Int? = null
        var notifierVersion = 0
        while (true) {
            val event = read()
            if (event.objectId == listed) break
            if (event.objectId != registry || event.opcode != GLOBAL) continue
            val name = event.body.getInt()
            when (event.body.getText()) {
                "wl_seat" -> if (seat == null) seat = name
                "ext_idle_notifier_v1" -> {
                    notifier = name
                    notifierVersion = event.body.getInt()
                }
            }
        }
        return if (seat != null && notifier != null) IdleGlobals(seat, notifier, notifierVersion) else null
    }

    private var registry = 0

    /** Has the compositor send one event, for the returned id, once it has handled every request so far. */
    suspend fun sync(): Int = nextId++.also { id -> request(DISPLAY, SYNC) { putInt(id) } }

    suspend fun bindNotifier(globals: IdleGlobals) = IdleNotifier(
        seat = bind(globals.seat, "wl_seat", version = 1),
        id = bind(globals.notifier, "ext_idle_notifier_v1", version = if (globals.tellsInputAlone) 2 else 1),
    )

    /**
     * Asks to be told when there was no input for [after], and when it resumes; returns the notification's id. What keeps
     * the screen on counts as input, unless only [inputAlone] does.
     */
    suspend fun notifyIdle(notifier: IdleNotifier, after: Duration, inputAlone: Boolean = false): Int {
        val notification = nextId++
        request(notifier.id, if (inputAlone) GET_INPUT_IDLE_NOTIFICATION else GET_IDLE_NOTIFICATION) {
            putInt(notification)
            putInt(after.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
            putInt(notifier.seat)
        }
        return notification
    }

    suspend fun dropNotification(notification: Int) = request(notification, DESTROY) {}

    private suspend fun bind(name: Int, interfaceName: String, version: Int): Int {
        val id = nextId++
        request(registry, BIND) {
            putInt(name)
            putText(interfaceName)
            putInt(version)
            putInt(id)
        }
        return id
    }

    private suspend fun request(objectId: Int, opcode: Int, arguments: ByteBuffer.() -> Unit) {
        val message = ByteBuffer.allocate(MAX_REQUEST_BYTES).order(ByteOrder.nativeOrder())
        message.position(HEADER_BYTES)
        message.arguments()
        message.putInt(0, objectId)
        message.putInt(Int.SIZE_BYTES, (message.position() shl 16) or opcode)
        message.flip()
        onChannel { while (message.hasRemaining()) channel.write(message) }
    }

    /** The next event. An error the compositor reports is final and throws. */
    suspend fun read(): WaylandEvent = onChannel {
        val header = readFully(HEADER_BYTES)
        val objectId = header.getInt()
        val sizeAndOpcode = header.getInt()
        val size = sizeAndOpcode ushr 16
        if (size < HEADER_BYTES) throw IOException("Malformed Wayland event")
        val event = WaylandEvent(objectId, sizeAndOpcode and 0xFFFF, readFully(size - HEADER_BYTES))
        if (objectId == DISPLAY && event.opcode == ERROR) {
            val refused = event.body.getInt()
            val code = event.body.getInt()
            throw IOException("The compositor refused a request: error $code on object $refused: ${event.body.getText()}")
        }
        event
    }

    /** Cancelling interrupts [block], which closes the channel; that is no failure of the connection. */
    private suspend fun <T> onChannel(block: () -> T): T = try {
        runInterruptible(Dispatchers.IO, block)
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    }

    private fun readFully(size: Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(size).order(ByteOrder.nativeOrder())
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) throw EOFException("The compositor closed the connection")
        }
        return buffer.flip()
    }

    override fun close() = channel.close()

    /** A string: its length with the closing zero, then the bytes, padded to whole words. */
    private fun ByteBuffer.putText(text: String) {
        val bytes = text.encodeToByteArray()
        putInt(bytes.size + 1)
        put(bytes)
        repeat(padded(bytes.size + 1) - bytes.size) { put(0) }
    }

    private fun ByteBuffer.getText(): String {
        val length = getInt()
        if (length !in 1..remaining()) throw IOException("Malformed Wayland string")
        val bytes = ByteArray(padded(length)).also(::get)
        return bytes.decodeToString(0, length - 1)
    }

    private fun padded(size: Int): Int = (size + 3) / 4 * 4

    private companion object {
        /** `wl_display`, which every connection starts with. */
        const val DISPLAY = 1
        const val SYNC = 0
        const val GET_REGISTRY = 1
        const val ERROR = 0

        /** `wl_registry`. */
        const val BIND = 0
        const val GLOBAL = 0

        /** `ext_idle_notifier_v1`. */
        const val GET_IDLE_NOTIFICATION = 1
        const val GET_INPUT_IDLE_NOTIFICATION = 2

        /** `ext_idle_notification_v1`. */
        const val DESTROY = 0
        const val HEADER_BYTES = 8
        const val MAX_REQUEST_BYTES = 256
    }
}
