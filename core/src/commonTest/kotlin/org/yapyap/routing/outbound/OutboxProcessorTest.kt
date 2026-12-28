package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.ConcurrencyTrackingTorTransport
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.routing.router.RecordingPacketOutbox
import org.yapyap.routing.router.RoutingKernel
import org.yapyap.routing.router.testRoutingContext
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OutboxProcessorTest {

    private val localPeer = PeerId("outboxproc-local")
    private val remotePeer = PeerId("outboxproc-remote")
    private val now = epochSeconds(10_000)

    private val stores = TestStores()
    private val identity = FakeIdentities(
        localDeviceId = localPeer,
        torEndpoints = mapOf(remotePeer to TorEndpoint("peer.onion", 443)),
    )

    @AfterTest
    fun close() = stores.close()

    @Test
    fun processDue_dispatchesDueEntriesInParallel() = runTest {
        val tor = ConcurrencyTrackingTorTransport(sendDelayMillis = 200)
        val outbox = RecordingPacketOutbox(stores.outbox)
        val processor =
            RoutingKernel(testRoutingContext(identity, tor), outbox, stores.deduplicator).outboxProcessor
        val envelopes = List(2) { testEnvelope(localPeer, remotePeer) }
        envelopes.forEach { outbox.enqueue(it, now) }

        processor.processDue()

        assertEquals(envelopes.map { it.packetId }.toSet(), tor.sends.map { it.second.packetId }.toSet())
        assertEquals(2, tor.sends.size)
        assertEquals(2, tor.maxConcurrentSends)
    }

    @Test
    fun processDue_dispatchFailure_stillRecordsAttempt() = runTest {
        val tor = RecordingTorTransport()
        tor.failNextSend = true
        val h = KernelHarness(identity, stores, tor)
        val envelope = testEnvelope(localPeer, remotePeer)
        h.outbox.enqueue(envelope, now)

        h.processor.processDue()

        assertEquals(listOf(envelope.packetId), h.outbox.recordAttemptCalls)
        assertEquals(1L, h.outbox.row(envelope.packetId)?.attempts)
    }
}
