package org.yapyap.routing.router

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * Unknown-device policy of the inbound envelope processor: sources with no devices row are
 * untrusted by default (silent drop, no disposition, no reachability mark). The single
 * exception is [PacketType.BOOTSTRAP], whose packets carry their own out-of-band
 * authentication enforced inside the bootstrap handler. BANNED always wins, even for
 * BOOTSTRAP.
 */
class UnknownDevicePolicyTest {

    private val localPeer = PeerId("unknownpolicylocaldevice000000000000000000000000000000000000")
    private val knownPeer = PeerId("unknownpolicyknowndevice000000000000000000000000000000000000")
    private val knownPeer2 = PeerId("unknownpolicyknowndevice2000000000000000000000000000000000000")
    private val unknownPeer = PeerId("unknownpolicyunknowndevice00000000000000000000000000000000")
    private val bannedPeer = PeerId("unknownpolicybanneddevice0000000000000000000000000000000000")
    private val account = AccountId("unknown-policy-account")
    private val senderTor = TorEndpoint("sender.onion", 80)

    private fun harness(
        stores: TestStores,
        peers: List<PeerId> = listOf(knownPeer),
        torEndpoints: Map<PeerId, TorEndpoint> = emptyMap(),
        config: RouterConfig = RouterConfig(),
    ) = RouterHarness(
        FakeIdentities(localPeer, devices = mapOf(account to peers), torEndpoints = torEndpoints),
        stores,
        tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
        config = config,
    )

    private fun plaintextMessagePayload(text: String = "hello-unknown-policy"): ByteArray =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = account,
            prevIds = emptyList(),
            createdAt = epochSeconds(0L),
            text = text,
            authorDeviceId = knownPeer,
        ).encode()

    private fun messageRoutingHeader(origin: PeerId = knownPeer, finalTarget: PeerId = localPeer): ByteArray =
        MessageHeader(origin, finalTarget).encode()

    private fun message(
        source: PeerId = knownPeer,
        from: TorEndpoint = senderTor,
        routingHeader: ByteArray = messageRoutingHeader(),
        content: ByteArray = plaintextMessagePayload(),
    ) = TorIncomingEnvelope(
        from,
        testEnvelope(source, localPeer, routingHeader = routingHeader, content = content),
    )

    private fun bootstrap(source: PeerId) = TorIncomingEnvelope(
        senderTor,
        // Not a valid bootstrap header: the packet must pass the unknown-device gate and be rejected by the handler.
        testEnvelope(source, localPeer, PacketType.BOOTSTRAP, routingHeader = byteArrayOf(0x00, 0x01, 0x02)),
    )

    /**
     * [dropped] arrives, then a message of [knownPeer]. Inbound packets are handled in turn, so once that one is
     * answered the first was dealt with: it must not have reached dedup, nor been answered.
     */
    private suspend fun RouterHarness.assertDroppedSilently(dropped: TorIncomingEnvelope) {
        val marker = message()
        tor.tryEmitIncoming(dropped)
        tor.tryEmitIncoming(marker)
        val sent = tor.awaitSends(1).single().second

        assertEquals(listOf(marker.envelope.packetId), dedup.firstSeenCalls.map { it.first })
        assertEquals(marker.envelope.packetId, assertIs<SystemPayload.PacketAck>(SystemPayload.decode(sent.routingHeader)).packetId)
    }

    @Test
    fun messageFromUnknownDevice_droppedSilently_noDisposition_noDedup() = routerTest { stores ->
        val h = harness(stores)
        h.running {
            h.assertDroppedSilently(message(source = unknownPeer))
        }
    }

    @Test
    fun reachability_markedForKnownDevice_notForUnknownDevice() = routerTest { stores ->
        val h = harness(stores)
        h.running {
            // The known device's message doubles as the control: the wiring records reachability for its traffic.
            h.assertDroppedSilently(message(source = unknownPeer))

            assertFalse(unknownPeer in h.availability.lastSeen, "unknown device must not enter availability math")
            assertTrue(knownPeer in h.availability.lastSeen)
        }
    }

    @Test
    fun bootstrapFromUnknownDevice_reachesHandler_decodeFailedNack() = routerTest { stores ->
        val h = harness(stores)
        h.running {
            val incoming = bootstrap(unknownPeer)
            h.tor.tryEmitIncoming(incoming)
            // NACKed back to the transport-proven endpoint.
            val sent = h.tor.awaitSends(1).single().second

            // Passed the gate (dedup consulted once), rejected by BootstrapInboundHandler.
            assertEquals(1, h.dedup.firstSeenCalls.size)
            assertSystemNack(sent, incoming.envelope.packetId, PacketNackReason.DECODE_FAILED)
        }
    }

    @Test
    fun bootstrapFromBannedDevice_droppedSilently_bannedWinsOverCarveOut() = routerTest { stores ->
        val h = harness(stores)
        h.identity.deviceStatuses[bannedPeer] = IdentityStatus.BANNED
        h.running {
            h.assertDroppedSilently(bootstrap(bannedPeer))
        }
    }

    @Test
    fun rotationHealsMapping_onAuthenticatedInboundFromNewOnion() = routerTest { stores ->
        val newTor = TorEndpoint("peer-new.onion", 80)
        val h = harness(stores, torEndpoints = mapOf(knownPeer to TorEndpoint("peer-old.onion", 80)))
        h.running {
            // Known peer rotated its onion: the first authenticated packet from the new
            // onion heals the stored mapping (and the ACK still goes to the proven onion).
            h.tor.tryEmitIncoming(message(from = newTor))
            val (endpoint, _) = h.tor.awaitSends(1).single()

            // router.start() records the local endpoint; the rotation heal must be the only write for the peer.
            assertEquals(listOf(knownPeer to newTor), h.identity.torUpdates.filter { it.first == knownPeer })
            assertEquals(newTor, endpoint)
        }
    }

    @Test
    fun spoofedClaim_rejectedPacket_doesNotOverwriteMapping() = routerTest { stores ->
        val h = harness(stores, torEndpoints = mapOf(knownPeer to TorEndpoint("peer-real.onion", 80)))
        h.running {
            // Attacker claims a known peer's device id from their own onion. The packet
            // fails authentication (DECODE_FAILED) and is NACKed — but the mapping must
            // stay untouched: writes happen only on authenticated packets.
            val spoofed = message(
                from = TorEndpoint("attacker.onion", 80),
                routingHeader = byteArrayOf(0x00, 0x01, 0x02),
                content = byteArrayOf(),
            )
            h.tor.tryEmitIncoming(spoofed)
            val sent = h.tor.awaitSends(1).single().second

            assertTrue(h.identity.torUpdates.none { it.first == knownPeer })
            assertSystemNack(sent, spoofed.envelope.packetId, PacketNackReason.DECODE_FAILED)
        }
    }

    @Test
    fun relayTransit_verifiedSuccess_healsMapping() = routerTest { stores ->
        val h = harness(
            stores,
            peers = listOf(knownPeer, knownPeer2),
            torEndpoints = mapOf(
                knownPeer to TorEndpoint("sender-real.onion", 80),
                knownPeer2 to TorEndpoint("peer2.onion", 80),
            ),
        )
        h.running {
            // Relay transit: binary target is local (passes the gate) but the inner
            // message is for another peer. The hop signature verified the outer source,
            // so endpoint healing applies to relayed traffic as well (envelope-redesign §3.1):
            // the sender's mapping moves to the arrival onion.
            h.tor.tryEmitIncoming(
                message(
                    from = TorEndpoint("transit-arrival.onion", 80),
                    routingHeader = messageRoutingHeader(origin = knownPeer, finalTarget = knownPeer2),
                    content = plaintextMessagePayload("relay-me"),
                ),
            )
            h.tor.awaitSends { it.packetType == PacketType.SYSTEM }

            assertTrue(h.identity.torUpdates.any { it.first == knownPeer }, "hop-verified relay transit heals the mapping")
        }
    }

    @Test
    fun relayTransit_largerThanMessagePledge_declinedAndNotStored() = routerTest { stores ->
        val h = harness(
            stores,
            peers = listOf(knownPeer, knownPeer2),
            torEndpoints = mapOf(knownPeer to senderTor, knownPeer2 to TorEndpoint("peer2.onion", 80)),
            // A 16-byte pledge, half of it for messages: no relay copy fits.
            config = RouterConfig(relayStoragePledgeBytes = 16, fileRelayShare = 0.5),
        )
        h.running {
            val incoming = message(
                routingHeader = messageRoutingHeader(origin = knownPeer, finalTarget = knownPeer2),
                content = ByteArray(64),
            )
            h.tor.tryEmitIncoming(incoming)
            val nack = h.tor.awaitSends { it.packetType == PacketType.SYSTEM }.single().second

            assertEquals(0L, stores.outbox.relayCacheBytes())
            assertSystemNack(nack, incoming.envelope.packetId, PacketNackReason.DECLINED)
        }
    }

    private fun assertSystemNack(envelope: BinaryEnvelope, expectedPacketId: Uuid, expectedReason: PacketNackReason) {
        assertEquals(PacketType.SYSTEM, envelope.packetType)
        val payload = assertIs<SystemPayload.PacketNack>(SystemPayload.decode(envelope.routingHeader))
        assertEquals(expectedPacketId, payload.packetId)
        assertEquals(expectedReason, payload.reason)
    }
}
