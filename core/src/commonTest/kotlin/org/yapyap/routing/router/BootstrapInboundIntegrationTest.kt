package org.yapyap.routing.router

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import org.yapyap.crypto.e2ee.buildTestPeerIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protection.envelope.BootstrapProtection
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.Intro
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

/**
 * Full-path inbound check: a bootstrap intro from a sponsor the newcomer has NEVER seen (no device
 * row, no Tor endpoint — the pre-bootstrap chicken-and-egg) must be tolerated by
 * [InboundEnvelopeProcessor.handleTorInbound], authenticated by the preshared-key AEAD, and surfaced
 * on [Router.bootstrapPackets].
 */
class BootstrapInboundIntegrationTest {

    @Test
    fun introFromUnknownSponsor_isTolerated_emitsEvent() = routerTest { stores ->
        val crypto = DefaultCryptoProvider()
        val secret = ByteArray(32) { 9 }
        val clock = FakeClock(epochSeconds(10_000L))

        val newcomer = buildTestPeerIdentity(crypto, "inbound-newcomer")
        val sponsor = buildTestPeerIdentity(crypto, "inbound-sponsor")

        val identity = FakeIdentities(localDeviceId = newcomer.device.deviceId, local = newcomer, crypto = crypto)
        val h = RouterHarness(
            identity,
            stores,
            tor = RecordingTorTransport(TorEndpoint("newcomer.onion", 80)),
            clock = clock,
            protections = ratchetProtections(identity, clock, crypto, bootstrapKeys = { secret.copyOf() }),
        )
        h.running {
            val payload = Intro(
                version = 1,
                account = AccountIdentity(AccountId("sponsor-account"), "Sponsor", signingKey = null),
                device = sponsor.device,
                deviceType = DeviceType.DESKTOP,
                torEndpoint = TorEndpoint("sponsor.onion", 80),
                dagHeadTipIds = emptyList(),
            )
            val bootstrapEnvelope = BootstrapProtection(crypto) { secret.copyOf() }
                .protect(
                    payload,
                    source = sponsor.device.deviceId,
                    target = newcomer.device.deviceId,
                    sharedSecret = secret.copyOf(),
                )
            val binary = BinaryEnvelope(
                packetId = Uuid.random(),
                packetType = PacketType.BOOTSTRAP,
                dispositionRequested = true,
                createdAt = clock.now(),
                expiresAt = clock.now() + 1.minutes,
                source = sponsor.device.deviceId,
                target = newcomer.device.deviceId,
                routingHeader = bootstrapEnvelope.header.encode(),
                content = bootstrapEnvelope.content,
                signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
            )

            // Subscribed before emitting: bootstrapPackets has no replay.
            val firstEvent = async(start = CoroutineStart.UNDISPATCHED) { h.router.bootstrap.bootstrapPackets.first() }

            h.tor.tryEmitIncoming(
                TorIncomingEnvelope(source = TorEndpoint("sponsor.onion", 80), envelope = binary),
            )

            assertEquals(sponsor.device.deviceId, firstEvent.await().payload.device.deviceId)
            // Endpoint-claim policy: the unknown sponsor's transport onion must not
            // create a mapping — the newcomer learns the sponsor's endpoint from the
            // AEAD-bound intro payload instead.
            assertTrue(identity.torUpdates.none { it.first == sponsor.device.deviceId })
        }
    }
}
