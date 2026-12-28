package org.yapyap.routing.policy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testRoutingContext
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.transport.webrtc.RecordingWebRtcTransport

class DefaultSyncPeerPolicyTest {

    private val localDevice = PeerId("policy-local-device")
    private val peerA = PeerId("policy-peer-a")
    private val peerB = PeerId("policy-peer-b")

    private val webRtc = RecordingWebRtcTransport()

    private fun context(torLinked: List<PeerId> = emptyList()): RoutingContext {
        val ctx = testRoutingContext(FakeIdentities(localDevice), webRtc = webRtc)
        torLinked.forEach { ctx.torPeers.bind(it, TorEndpoint("${it.id}.onion", 80)) }
        return ctx
    }

    @Test
    fun prefersWebRtcLinkOverTorLink() = runTest {
        val ctx = context(torLinked = listOf(peerB))
        webRtc.openSession(peerA)
        // Opening is not usability: the policy prefers a usable channel.
        webRtc.simulateEnvelopeChannelOpen(peerA)

        assertEquals(peerA, DefaultSyncPeerPolicy(ctx).pickNextDevice(listOf(peerB, peerA), emptySet()))
    }

    @Test
    fun unlinkedDevicesAreNeverAsked() = runTest {
        // A device that merely looks online would leave the request waiting for a link.
        val ctx = context()

        assertNull(DefaultSyncPeerPolicy(ctx).pickNextDevice(listOf(peerA, peerB), emptySet()))
    }

    @Test
    fun skipsDeclinedDevices() = runTest {
        val ctx = context(torLinked = listOf(peerA, peerB))

        assertNull(DefaultSyncPeerPolicy(ctx).pickNextDevice(listOf(peerA, peerB), setOf(peerA, peerB)))
    }

    @Test
    fun unansweredDevicesGoLast() = runTest {
        val ctx = context(torLinked = listOf(peerA, peerB))
        val policy = DefaultSyncPeerPolicy(ctx)

        assertEquals(peerB, policy.pickNextDevice(listOf(peerA, peerB), emptySet(), unanswered = setOf(peerA)))
        assertEquals(peerA, policy.pickNextDevice(listOf(peerA), emptySet(), unanswered = setOf(peerA)))
    }
}
