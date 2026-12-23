package org.yapyap.headless

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class ControlSocketTest {
    private val socketFile = Files.createTempDirectory("relay-socket").resolve("control.sock")

    @Test
    fun send_toServingNode_getsTheHandlersReply() = runBlocking {
        val server = ControlServer(socketFile).apply { bind() }
        val serving = launch { server.serve { command -> "you said $command\n" } }

        val reply = withContext(Dispatchers.IO) { sendControlCommand(socketFile, "status") }

        assertEquals("you said status\n", reply)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(socketFile)))
        serving.cancel()
        server.close()
    }

    @Test
    fun send_afterRebind_reachesTheNewSocket() = runBlocking {
        val server = ControlServer(socketFile).apply { bind() }
        val serving = launch { server.serve { command -> if (command == "reset") { server.bind(); "reset\n" } else "ok\n" } }

        assertEquals("reset\n", withContext(Dispatchers.IO) { sendControlCommand(socketFile, "reset") })
        assertEquals("ok\n", withContext(Dispatchers.IO) { sendControlCommand(socketFile, "status") })
        serving.cancel()
        server.close()
    }

    @Test
    fun clientThatLeavesBeforeItsReply_doesNotEndTheServer() = runBlocking {
        val server = ControlServer(socketFile).apply { bind() }
        val clientGone = CompletableDeferred<Unit>()
        val serving = launch {
            server.serve { command ->
                if (command == "slow") clientGone.await()
                "ok\n".repeat(if (command == "slow") 1_000_000 else 1)
            }
        }

        withContext(Dispatchers.IO) {
            SocketChannel.open(UnixDomainSocketAddress.of(socketFile)).use {
                it.write(ByteBuffer.wrap("slow\n".encodeToByteArray()))
            }
            clientGone.complete(Unit)
            assertEquals("ok\n", sendControlCommand(socketFile, "status"))
        }
        serving.cancel()
        server.close()
    }

    @Test
    fun clientThatSendsNothing_isDroppedForTheNext() = runBlocking {
        val server = ControlServer(socketFile, commandTimeout = 200.milliseconds).apply { bind() }
        val serving = launch { server.serve { "ok\n" } }

        withContext(Dispatchers.IO) {
            SocketChannel.open(UnixDomainSocketAddress.of(socketFile)).use {
                assertEquals("ok\n", sendControlCommand(socketFile, "status"))
            }
        }
        serving.cancel()
        server.close()
    }

    @Test
    fun verbThatCancelsTheServer_stillAnswers() = runBlocking {
        val server = ControlServer(socketFile).apply { bind() }
        lateinit var serving: Job
        serving = launch { server.serve { serving.cancel(); "Stopping.\n" } }

        assertEquals("Stopping.\n", withContext(Dispatchers.IO) { sendControlCommand(socketFile, "stop") })
        server.close()
    }
}
