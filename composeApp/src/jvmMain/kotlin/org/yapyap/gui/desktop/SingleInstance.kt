package org.yapyap.gui.desktop

import org.yapyap.gui.session.runGuarded
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.yapyap.gui.platform.DesktopOs

private const val OPEN_WINDOW: Byte = 1
private const val STAY_HIDDEN: Byte = 0

/**
 * Lets a second start on the same data directory bring the running app's window up instead of failing on the directory's
 * lock. The running app listens on a socket named for the directory, in a folder only this user can reach; one whose
 * socket nobody answers any more left it behind, and the next start takes it over.
 */
class SingleInstance private constructor(private val socket: Path, private val server: ServerSocketChannel) : AutoCloseable {

    /** Calls [onOpen] for each later start that wants the window. */
    fun listen(onOpen: () -> Unit) {
        thread(isDaemon = true, name = "yapyap-single-instance") {
            while (server.isOpen) {
                val asked = runGuarded {
                    server.accept().use { client ->
                        val message = ByteBuffer.allocate(1)
                        client.read(message) == 1 && message[0] == OPEN_WINDOW
                    }
                }.getOrDefault(false)
                if (asked) onOpen()
            }
        }
    }

    /** From now on a start is a new app's: this one is quitting. */
    override fun close() {
        runGuarded { server.close() }
        runGuarded { Files.deleteIfExists(socket) }
    }

    sealed interface Claim {
        /** This process is the one app on the directory. */
        class First(val instance: SingleInstance) : Claim

        /** The app runs already and was told of this start. */
        data object Running : Claim

        /** The system offers no private place for the socket: a second start meets the directory's lock. */
        data object Unsupported : Claim
    }

    companion object {
        /**
         * Claims [dataDirectory] for this process, or tells the app that runs on it: to show its window, or nothing for a
         * [hidden] start.
         */
        fun claim(dataDirectory: Path, hidden: Boolean, socketDirectory: Path? = privateDirectory()): Claim {
            val socket = socketDirectory?.resolve(socketName(dataDirectory)) ?: return Claim.Unsupported
            val address = UnixDomainSocketAddress.of(socket)
            if (tell(address, hidden)) return Claim.Running
            return runGuarded {
                Files.deleteIfExists(socket)
                val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(address)
                Claim.First(SingleInstance(socket, server))
            }.getOrDefault(Claim.Unsupported)
        }

        private fun tell(address: UnixDomainSocketAddress, hidden: Boolean): Boolean = runGuarded {
            SocketChannel.open(address).use {
                it.write(ByteBuffer.wrap(byteArrayOf(if (hidden) STAY_HIDDEN else OPEN_WINDOW)))
            }
        }.isSuccess

        /** Short, as a socket's path may only be some 100 characters long. */
        private fun socketName(dataDirectory: Path): String {
            val directory = runGuarded { dataDirectory.toRealPath() }.getOrDefault(dataDirectory.toAbsolutePath().normalize())
            val digest = MessageDigest.getInstance("SHA-256").digest(directory.toString().encodeToByteArray())
            return "yapyap-${digest.toHexString().take(16)}.sock"
        }

        /** Linux has one per session; the temporary directory of macOS and Windows is the user's own. */
        private fun privateDirectory(): Path? =
            if (DesktopOs.current == DesktopOs.Linux) {
                System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }?.let(Path::of)
            } else {
                Path.of(System.getProperty("java.io.tmpdir"))
            }
    }
}
