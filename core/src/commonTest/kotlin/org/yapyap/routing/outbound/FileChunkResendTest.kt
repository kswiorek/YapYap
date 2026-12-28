package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.TransferId
import org.yapyap.routing.link.PeerLinkUp
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.testEnvelope
import org.yapyap.routing.router.RouterTransport
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.RetryClass
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * When a file chunk nobody confirmed goes out again (docs/modules/file/design.md §6.2): a link delivers in order, so
 * a chunk on a link that still confirms others is on its way, and sending it again only slows the link down.
 */
class FileChunkResendTest {

    private val localPeer = PeerId("chunkresendlocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("chunkresendremotebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteTor = TorEndpoint("peer.onion", 443)
    private val retryDelay = 10.seconds

    private val stores = TestStores()
    private val clock = FakeClock(epochSeconds(10_000L))
    private val h = KernelHarness(
        FakeIdentities(localDeviceId = localPeer, torEndpoints = mapOf(remotePeer to remoteTor)),
        stores,
        clock = clock,
        config = RouterConfig(
            fileChunkRetryDelay = retryDelay,
            outboxMaxInFlightPerTarget = 16,
        ),
    )
    private val tor = h.tor
    private val processor = h.processor

    @AfterTest
    fun close() = stores.close()

    private suspend fun enqueueChunk(): Uuid {
        val chunk = testEnvelope(
            localPeer, remotePeer, PacketType.FILE, createdAt = clock.now(), routingHeader = ByteArray(16) { 7 },
        )
        h.outbox.enqueue(
            chunk,
            nextRetryAt = clock.now(),
            tag = OutboxTag.FileTransfer(TransferId(Uuid.random())),
            retryClass = RetryClass.FLAT,
        )
        return chunk.packetId
    }

    /** Sends [count] chunks, one after the other. */
    private suspend fun sendChunks(count: Int): List<Uuid> = List(count) {
        enqueueChunk().also { processor.processDue() }
    }

    private suspend fun passes(time: Duration) {
        clock.advanceBy(time)
        processor.processDue()
    }

    private fun timesSent(packetId: Uuid): Int = tor.sends.count { it.second.packetId == packetId }

    @Test
    fun unconfirmedChunk_linkStillConfirmsEarlierOnes_isNotSentAgain() = runTest {
        val chunks = sendChunks(8)

        // One confirmation every 4 s: the last chunk waits 32 s for its own.
        chunks.forEach { chunk ->
            passes(4.seconds)
            processor.onDisposition(chunk)
            processor.processDue()
        }

        assertEquals(chunks.associateWith { 1 }, chunks.associateWith(::timesSent))
    }

    @Test
    fun unconfirmedChunk_laterOneConfirmed_goesAgainAfterTheRetryDelay() = runTest {
        val (first, second) = sendChunks(2)
        passes(4.seconds)
        processor.onDisposition(second)

        passes(9.seconds)
        assertEquals(1, timesSent(first), "its confirmation may be just behind")
        passes(1.seconds)

        assertEquals(2, timesSent(first))
    }

    @Test
    fun overtakenChunk_linkKeepsConfirmingOthers_stillGoesAgain() = runTest {
        val chunks = sendChunks(6)
        val refused = chunks.first()

        chunks.drop(1).forEach { chunk ->
            passes(4.seconds)
            processor.onDisposition(chunk)
        }

        assertEquals(2, timesSent(refused), "it arrived and was held back there, so it has to be sent again")
    }

    @Test
    fun unconfirmedChunk_silentLink_goesAgainAfterTheRetryDelay() = runTest {
        val (chunk) = sendChunks(1)

        passes(9.seconds)
        assertEquals(1, timesSent(chunk))
        passes(1.seconds)

        assertEquals(2, timesSent(chunk))
    }

    @Test
    fun unconfirmedChunk_peerShowsUpOnALinkThatStayedUp_isNotSentAgain() = runTest {
        val (chunk) = sendChunks(1)

        processor.onPeerOnline(remotePeer)
        processor.processDue()

        assertEquals(1, timesSent(chunk))
    }

    @Test
    fun unconfirmedChunk_otherTransportComesUp_isNotSentAgain() = runTest {
        val (chunk) = sendChunks(1)

        processor.onLinkUp(PeerLinkUp(remotePeer, RouterTransport.WEBRTC))
        processor.processDue()

        assertEquals(1, timesSent(chunk))
    }

    @Test
    fun unconfirmedChunk_itsLinkReplaced_goesAgainAtOnce() = runTest {
        val (chunk) = sendChunks(1)

        processor.onLinkUp(PeerLinkUp(remotePeer, RouterTransport.TOR))
        processor.processDue()

        assertEquals(2, timesSent(chunk))
    }

    @Test
    fun failedSend_goesAgainAfterTheRetryDelay_howeverBusyTheLink() = runTest {
        val (other) = sendChunks(1)
        tor.failNextSend = true
        val failed = enqueueChunk().also { processor.processDue() }
        assertEquals(0, timesSent(failed))

        passes(9.seconds)
        processor.onDisposition(other)
        passes(1.seconds)

        assertEquals(1, timesSent(failed))
    }

    @Test
    fun chunkThatTookLongToWrite_waitsForItsConfirmationFromThen() = runTest {
        tor.beforeSend = { _, _ -> clock.advanceBy(30.seconds) }
        val (chunk) = sendChunks(1)
        tor.beforeSend = null

        passes(9.seconds)
        assertEquals(1, timesSent(chunk))
        passes(1.seconds)

        assertEquals(2, timesSent(chunk))
    }
}
