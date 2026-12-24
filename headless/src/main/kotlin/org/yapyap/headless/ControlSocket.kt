package org.yapyap.headless

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The relay's control socket (docs/modules/headless/plan.md §10): a Unix domain socket, mode 0600, one line-oriented exchange
 * per connection — the client sends a verb line, the node answers with text and closes. Clients are served one at a
 * time, so one that sends nothing is dropped after [commandTimeout].
 */
internal class ControlServer(
    private val socketFile: Path,
    private val commandTimeout: Duration = 5.seconds,
) : AutoCloseable {
    private var channel: ServerSocketChannel? = null

    /** Binds the socket afresh (a reset wipes the data directory, socket file included). */
    fun bind() {
        close()
        Files.createDirectories(socketFile.parent)
        Files.deleteIfExists(socketFile)
        val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
        server.bind(UnixDomainSocketAddress.of(socketFile))
        runCatching { Files.setPosixFilePermissions(socketFile, PosixFilePermissions.fromString("rw-------")) }
        channel = server
    }

    /** Answers connections with [handle] until the coroutine is cancelled or the socket closes. */
    suspend fun serve(handle: suspend (String) -> String) {
        while (true) {
            val server = channel ?: return
            val client = try {
                runInterruptible(Dispatchers.IO) { server.accept() }
            } catch (e: IOException) {
                // Closed under us by a rebind (after a reset): pick up the new channel, or stop when closed for good.
                if (channel === server) return
                continue
            }
            try {
                client.use { answer(it, handle) }
            } catch (_: IOException) {
                // This client went away (Ctrl+C, a dropped ssh session) or sent nothing: the next one is served.
            }
        }
    }

    private suspend fun answer(client: SocketChannel, handle: suspend (String) -> String) {
        val command = readCommand(client)
        val reply = try {
            handle(command.trim())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            "error: ${e.message}\n"
        }
        // A verb that ends the process (`stop`) cancels this coroutine while its reply is still to be sent.
        withContext(NonCancellable + Dispatchers.IO) { writeFully(client, reply) }
    }

    private suspend fun readCommand(client: SocketChannel): String = try {
        withTimeout(commandTimeout) {
            runInterruptible(Dispatchers.IO) { Channels.newReader(client, Charsets.UTF_8).buffered().readLine().orEmpty() }
        }
    } catch (e: TimeoutCancellationException) {
        throw IOException("no command within $commandTimeout", e)
    }

    override fun close() {
        val server = channel ?: return
        channel = null
        runCatching { server.close() }
        runCatching { Files.deleteIfExists(socketFile) }
    }
}

/** Sends [command] to the node listening on [socketFile] and returns its reply. */
internal fun sendControlCommand(socketFile: Path, command: String): String =
    SocketChannel.open(UnixDomainSocketAddress.of(socketFile)).use { channel ->
        writeFully(channel, command + "\n")
        channel.shutdownOutput()
        Channels.newReader(channel, Charsets.UTF_8).readText()
    }

private fun writeFully(channel: SocketChannel, text: String) {
    val buffer = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
    while (buffer.hasRemaining()) channel.write(buffer)
}
