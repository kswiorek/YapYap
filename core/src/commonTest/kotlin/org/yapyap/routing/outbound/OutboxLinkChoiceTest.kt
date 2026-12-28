package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** Which open link a packet takes when WebRTC noticed that it lost the peer but has not given up on it. */
class OutboxLinkChoiceTest {

    private val localPeer = PeerId("linkchoice-local")
    private val remotePeer = PeerId("linkchoice-remote")
    private val remoteTor = TorEndpoint("peer.onion", 443)

    private val stores = TestStores()
    private val clock = FakeClock(epochSeconds(10_000))
    private val h = KernelHarness(
        FakeIdentities(localDeviceId = localPeer, torEndpoints = mapOf(remotePeer to remoteTor)),
        stores,
        clock = clock,
    )

    @AfterTest
    fun close() = stores.close()

    private suspend fun enqueueMessage() =
        h.outbox.enqueue(testEnvelope(localPeer, remotePeer, createdAt = clock.now()), nextRetryAt = clock.now())

    @Test
    fun webRtcInDoubt_everyAttemptTakesTor() = runTest {
        h.webRtc.simulateEnvelopeChannelOpen(remotePeer)
        h.webRtc.inDoubt += remotePeer
        enqueueMessage()

        repeat(3) {
            h.processor.processDue()
            clock.advanceBy(2.minutes)
        }

        assertEquals(0, h.webRtc.sendEnvelopeCalls.size)
        assertEquals(3, h.tor.sendVias.size)
    }

    @Test
    fun webRtcInDoubt_noOtherLink_isStillUsed() = runTest {
        h.tor.unlinkedEndpoints += remoteTor
        h.webRtc.simulateEnvelopeChannelOpen(remotePeer)
        h.webRtc.inDoubt += remotePeer
        enqueueMessage()

        h.processor.processDue()

        assertEquals(1, h.webRtc.sendEnvelopeCalls.size, "it may recover, and there is nothing better")
    }
}
