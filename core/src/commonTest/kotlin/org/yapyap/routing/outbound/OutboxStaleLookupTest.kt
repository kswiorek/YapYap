package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.router.KernelHarness
import org.yapyap.routing.router.testEnvelope
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.TransportException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * Tor remembers "descriptor not found" for minutes, and a found descriptor after its device
 * changed network, which dials then time out on. When the router has evidence the peer is
 * online (recent ping), that lookup is stale: the outbox must ask the transport to drop it
 * and retry soon, instead of failing until Tor forgets on its own.
 */
class OutboxStaleLookupTest {

    private val localPeer = PeerId("stalelookup-local")
    private val remotePeer = PeerId("stalelookup-remote")
    private val now = epochSeconds(10_000)

    private val stores = TestStores()
    private val clock = FakeClock(now)
    private val h = KernelHarness(
        FakeIdentities(
            localDeviceId = localPeer,
            devices = mapOf(AccountId("stale-lookup-account") to listOf(remotePeer)),
            torEndpoints = mapOf(remotePeer to TorEndpoint("peer.onion", 80)),
        ),
        stores,
        clock = clock,
    )

    @AfterTest
    fun close() = stores.close()

    private suspend fun peerIsOnline() = h.registry.markReachable(remotePeer, clock.now())

    /** Queues a message and runs the pass that sends it, which fails with [error]. */
    private suspend fun sendFailing(error: TransportException = TransportException.TorException.OnionNotFound("peer.onion")) {
        h.outbox.enqueue(testEnvelope(localPeer, remotePeer), nextRetryAt = now)
        h.tor.nextSendError = error
        h.processor.processDue()
    }

    private suspend fun timeOut() = sendFailing(TransportException.TorException.DialTimedOut("peer.onion"))

    @Test
    fun notFound_forOnlinePeer_refreshesAndRetriesSoon() = runTest {
        peerIsOnline()

        sendFailing()

        assertEquals(1, h.tor.refreshOnionLookupsCalls)
        assertEquals(listOf(remotePeer to now + 10.seconds), h.outbox.setDueForTargetCalls)
    }

    @Test
    fun dialTimedOut_forOnlinePeer_refreshesAndRetriesSoon() = runTest {
        peerIsOnline()

        timeOut()

        assertEquals(1, h.tor.refreshOnionLookupsCalls)
        assertEquals(listOf(remotePeer to now + 10.seconds), h.outbox.setDueForTargetCalls)
    }

    @Test
    fun dialsKeepTimingOut_refreshesOncePerSignOfLife() = runTest {
        peerIsOnline()

        timeOut()
        timeOut()
        assertEquals(1, h.tor.refreshOnionLookupsCalls, "a peer that just vanished times out as well")
        assertEquals(1, h.outbox.setDueForTargetCalls.size, "the second time the normal backoff stays")

        clock.advanceBy(60.seconds)
        peerIsOnline()
        timeOut()
        assertEquals(2, h.tor.refreshOnionLookupsCalls)
    }

    @Test
    fun notFound_forOfflinePeer_refreshesOnlyOnceItIsOnline() = runTest {
        sendFailing()
        assertEquals(0, h.tor.refreshOnionLookupsCalls, "offline peer: 'not found' is expected, nothing is stale")
        assertEquals(emptyList(), h.outbox.setDueForTargetCalls)

        peerIsOnline()
        sendFailing()
        assertEquals(1, h.tor.refreshOnionLookupsCalls)
    }

    @Test
    fun peerComesOnlineAfterAFailedDial_keepsTheLookupsOfEverybody() = runTest {
        sendFailing()

        // It may well have dialed us: only a dial that fails again shows that the lookup is stale.
        peerIsOnline()
        h.processor.onPeerOnline(remotePeer)

        assertEquals(0, h.tor.refreshOnionLookupsCalls)
    }

    @Test
    fun throttledRefresh_keepsTheNormalBackoff() = runTest {
        peerIsOnline()
        h.tor.refreshOnionLookupsResult = false

        sendFailing()

        assertEquals(1, h.tor.refreshOnionLookupsCalls)
        assertEquals(emptyList(), h.outbox.setDueForTargetCalls)
    }

    @Test
    fun otherFailures_neverRefresh() = runTest {
        peerIsOnline()

        sendFailing(TransportException.TorException.SocksError("relay overloaded"))
        h.processor.onPeerOnline(remotePeer)

        assertEquals(0, h.tor.refreshOnionLookupsCalls)
    }
}
