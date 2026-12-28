package org.yapyap.transport.tor

import org.yapyap.transport.testEnvelope
import org.yapyap.testfixtures.TempDirs
import org.yapyap.transport.tor.backend.TOR_MAX_PAYLOAD_BYTES
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.logging.AppLog
import org.yapyap.testfixtures.PrintingAppLogger
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.backend.TorPublishState
import org.yapyap.transport.tor.transport.DefaultTorTransport
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Exercising [org.yapyap.transport.tor.backend.KmpTorBackend] and [DefaultTorTransport] against a real local Tor process.
 * These tests are **opt-in** (see `composeApp` Gradle: `-PintegrationTests=true`) because they are
 * slow and need a working Tor download/bootstrap on the host.
 */
class TorRealBackendTransportIntegrationTest {

    private val dirs = TempDirs()

    @BeforeTest
    fun installLogger() = AppLog.init(PrintingAppLogger())

    @AfterTest
    fun resetLogger() = AppLog.reset()
    @Test
    fun defaultTorTransport_withKmpTorBackend_sendsToSelfAndDecodesIncoming() = runBlocking {
        val tempDir = dirs.create("yapyap-tor-it")
        val backend = KmpTorBackend(
            torStateRootPath = tempDir,
            config = MutableStateFlow(
                TorBackendConfig(
                    startupTimeout = 180.seconds,
                )
            ),
        )
        val transport = DefaultTorTransport(backend = backend)
        val out = testEnvelope(content = byteArrayOf(0x0a, 0x0b, 0x0c))
        try {
            val localEndpoint = transport.start()
            // Dialing an onion before its descriptor is uploaded makes Tor cache
            // the miss and hold the stream for minutes; start() no longer waits
            // for bootstrap, so wait for the backend's own published signal.
            withTimeout(5.minutes) { backend.publishState.first { it == TorPublishState.PUBLISHED } }
            assertTrue(localEndpoint.onionAddress.endsWith(".onion"), "expected .onion from Tor")
            val received = withTimeout(300_000L.milliseconds) {
                coroutineScope {
                    val waitInbound = async {
                        transport.incoming.first()
                    }
                    transport.send(localEndpoint, out)
                    waitInbound.await()
                }
            }
            assertEquals(localEndpoint.onionAddress, received.source.onionAddress)
            assertEquals(localEndpoint.port, received.source.port)
            assertEquals(out.packetType, received.envelope.packetType)
            assertEquals(out.packetId, received.envelope.packetId)
            assertEquals(out.createdAt, received.envelope.createdAt)
            assertEquals(out.expiresAt, received.envelope.expiresAt)
            assertEquals(out.source, received.envelope.source)
            assertEquals(out.target, received.envelope.target)
            assertContentEquals(out.content, received.envelope.content)
            // A completed round trip means Tor bootstrapped; health must have
            // seen it through the STATUS_CLIENT events (parser vs real Tor lines).
            withTimeout(30_000L.milliseconds) { backend.health.first { it == TorHealth.Ready } }
            Unit
        } finally {
            runCatching { transport.stop() }
            runCatching { dirs.deleteAll() }
        }
    }

    @Test
    fun defaultTorTransport_sendsMaximumSizeMessage() = runBlocking {
        val tempDir = dirs.create("yapyap-tor-it")
        val backend = KmpTorBackend(
            torStateRootPath = tempDir,
            config = MutableStateFlow(
                TorBackendConfig(
                    startupTimeout = 180.seconds,
                )
            ),
        )
        val transport = DefaultTorTransport(backend = backend)
        // The largest content that still fits in a frame.
        val overhead = testEnvelope(content = ByteArray(0)).encode().size
        val out = testEnvelope(content = ByteArray(TOR_MAX_PAYLOAD_BYTES - overhead))
        try {
            val localEndpoint = transport.start()
            // Dialing an onion before its descriptor is uploaded makes Tor cache
            // the miss and hold the stream for minutes; start() no longer waits
            // for bootstrap, so wait for the backend's own published signal.
            withTimeout(5.minutes) { backend.publishState.first { it == TorPublishState.PUBLISHED } }
            assertTrue(localEndpoint.onionAddress.endsWith(".onion"), "expected .onion from Tor")
            val received = withTimeout(5.minutes) {
                coroutineScope {
                    val waitInbound = async {
                        transport.incoming.first()
                    }
                    transport.send(localEndpoint, out)
                    waitInbound.await()
                }
            }
            assertEquals(localEndpoint.onionAddress, received.source.onionAddress)
            assertEquals(localEndpoint.port, received.source.port)
            assertEquals(out.packetType, received.envelope.packetType)
            assertEquals(out.packetId, received.envelope.packetId)
            assertEquals(out.createdAt, received.envelope.createdAt)
            assertEquals(out.expiresAt, received.envelope.expiresAt)
            assertEquals(out.source, received.envelope.source)
            assertEquals(out.target, received.envelope.target)
            assertEquals(out.content.size, received.envelope.content.size)
        } finally {
            runCatching { transport.stop() }
            runCatching { dirs.deleteAll() }
        }
    }
}
