package org.yapyap.transport.tor

import io.ktor.network.sockets.*
import io.ktor.utils.io.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TOR_PROBE_NONCE_SIZE
import org.yapyap.transport.tor.backend.readExact
import org.yapyap.transport.tor.backend.writeTorProbe
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A connection that breaks costs the backend nothing: no uncaught thread error, which only the JVM lets a test see. */
class LoopbackTorBackendJvmTest {

    /** Sends [start] and nothing more, then expects a closed connection, no uncaught error and a backend that goes on. */
    private fun brokenConnection_leavesTheBackendAccepting(start: ByteArray) {
        val uncaught = Channel<Throwable>(Channel.UNLIMITED)
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.trySend(error) }
        try {
            loopbackTest {
                val port = LoopbackTorBackend.loopbackPortFor(backend().start())
                val broken = connect(port)
                val brokenInput = broken.openReadChannel()
                broken.openWriteChannel().run {
                    writeFully(start)
                    flushAndClose()
                }
                assertTrue(brokenInput.readBuffer().exhausted())

                val next = connect(port)
                val input = next.openReadChannel()
                val output = next.openWriteChannel()
                val nonce = ByteArray(TOR_PROBE_NONCE_SIZE) { it.toByte() }
                writeTorProbe(output, nonce)
                output.flush()
                assertContentEquals(nonce, input.readExact(TOR_PROBE_NONCE_SIZE))

                // An uncaught error arrives just after the connection is closed.
                assertNull(withTimeoutOrNull(200.milliseconds) { uncaught.receive() })
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test
    fun connectionCutOffEarly_leavesTheBackendAccepting() =
        brokenConnection_leavesTheBackendAccepting(byteArrayOf(0, 1))

    @Test
    fun connectionWithUnknownStart_leavesTheBackendAccepting() =
        brokenConnection_leavesTheBackendAccepting(byteArrayOf(0x7e, 0x7e, 0x7e, 0x7e))
}
