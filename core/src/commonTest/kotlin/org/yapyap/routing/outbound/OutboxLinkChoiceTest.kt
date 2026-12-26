package org.yapyap.routing.outbound

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.TrackingPacketOutbox
import org.yapyap.routing.router.outboxProcessorUnderTest
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/** Which open link a packet takes when WebRTC noticed that it lost the peer but has not given up on it. */
class OutboxLinkChoiceTest {

    private val localPeer = PeerId("linkchoicelocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val remotePeer = PeerId("linkchoiceremotebbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val remoteTor = TorEndpoint("peer.onion", 443)

    private val clock = FakeClock(epochSeconds(10_000L))
    private val tor = RecordingTorTransport()
    private val webRtc = RecordingWebRtcTransport()
    private val outbox = TrackingPacketOutbox()
    private val processor = outboxProcessorUnderTest(
        tor = tor,
        webRtc = webRtc,
        outbox = outbox,
        identity = FakeIdentityResolverForRouter(
            localDevice = DeviceIdentity(
                deviceId = localPeer,
                signingKey = SigningPublicKey(byteArrayOf(1)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
            ),
            torByPeer = mutableMapOf(remotePeer to remoteTor),
        ),
        clock = clock,
    )

    private suspend fun enqueueMessage() = outbox.enqueue(
        envelope = BinaryEnvelope(
            packetId = Uuid.random(),
            packetType = PacketType.MESSAGE,
            dispositionRequested = true,
            createdAt = clock.now(),
            expiresAt = clock.now() + 60.minutes,
            source = localPeer,
            target = remotePeer,
            routingHeader = ByteArray(16) { 7 },
            content = ByteArray(0),
            signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
        ),
        nextRetryAt = clock.now(),
    )

    @Test
    fun webRtcInDoubt_everyAttemptTakesTor() = runTest {
        webRtc.simulateEnvelopeChannelOpen(remotePeer)
        webRtc.inDoubt += remotePeer
        enqueueMessage()

        repeat(3) {
            processor.processDue()
            clock.advanceBy(2.minutes)
        }

        assertEquals(0, webRtc.sendEnvelopeCalls.size)
        assertEquals(3, tor.sendVias.size)
    }

    @Test
    fun webRtcInDoubt_noOtherLink_isStillUsed() = runTest {
        tor.unlinkedEndpoints += remoteTor
        webRtc.simulateEnvelopeChannelOpen(remotePeer)
        webRtc.inDoubt += remotePeer
        enqueueMessage()

        processor.processDue()

        assertEquals(1, webRtc.sendEnvelopeCalls.size, "it may recover, and there is nothing better")
    }
}
