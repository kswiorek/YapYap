package org.yapyap.headless

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
