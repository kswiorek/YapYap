package org.yapyap.routing.outbound

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RouterHarness
import org.yapyap.routing.router.routerTest
import org.yapyap.routing.router.systemEnvelope
import org.yapyap.routing.router.testEnvelope
import org.yapyap.routing.store.OutboxTag
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.tor.TorIncomingEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * A recovering device asks a device it has no row for yet. That device's ACK can't be
 * signature-checked, so before this exception it was dropped, the request was re-sent
 * every minute and the user saw no progress. The exception is narrow: only an ACK/NACK
 * for a BOOTSTRAP packet in our outbox addressed to exactly the replying device, and
 * nothing is ever sent back.
 */
class UnknownSourceDispositionTest {

    private val local = PeerId("dispositionlocalaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val sponsor = PeerId("dispositionsponsorbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
    private val stranger = PeerId("dispositionstrangercccccccccccccccccccccccccccccccccccccccccccccccc")
    private val other = PeerId("dispositionotherddddddddddddddddddddddddddddddddddddddddddddddddddd")
    private val sponsorTor = TorEndpoint("sponsor.onion", 80)
    private val now = epochSeconds(10_000)

    /** What one delivered disposition did. */
    private class Effect(val removed: List<Uuid>, val delivered: List<PeerId>, val sentBack: Int)

    /**
     * A router that knows no peers, with one queued packet of [type] to the sponsor (not due yet), receives what
     * [disposition] makes of that packet's id.
     */
    private suspend fun deliver(
        stores: TestStores,
        type: PacketType = PacketType.BOOTSTRAP,
        disposition: (Uuid) -> TorIncomingEnvelope,
    ): Pair<Uuid, Effect> {
        val h = RouterHarness(
            FakeIdentities(local),
            stores,
            tor = RecordingTorTransport(TorEndpoint("self.onion", 80)),
            config = RouterConfig(retryLoopMaxIdlePoll = 1.seconds),
        )

        suspend fun queue(packetType: PacketType, target: PeerId): Uuid {
            val envelope = testEnvelope(local, target, packetType)
            h.outbox.enqueue(
                envelope,
                nextRetryAt = now + 3_000.seconds,
                targetEndpoint = sponsorTor,
                tag = if (packetType == PacketType.BOOTSTRAP) OutboxTag.Bootstrap else null,
            )
            return envelope.packetId
        }

        val asked = queue(type, sponsor)
        // A request to another device, answered after the disposition under test: once its answer has had its effect,
        // so has the one before it.
        val marker = queue(PacketType.BOOTSTRAP, other)
        val delivered = MutableStateFlow<List<PeerId>>(emptyList())
        return h.running {
            coroutineScope {
                val collector = launch(start = CoroutineStart.UNDISPATCHED) {
                    h.router.bootstrap.deliveries.collect { d -> delivered.update { it + d.target } }
                }
                h.tor.tryEmitIncoming(disposition(asked))
                h.tor.tryEmitIncoming(answer(SystemPayload.PacketAck(marker, PacketType.BOOTSTRAP), from = other))
                delivered.first { other in it }
                h.outbox.awaitRemoved(marker)
                collector.cancel()
                asked to Effect(h.outbox.removeCalls - marker, delivered.value - other, h.tor.sendsExcludingHeartbeat().size)
            }
        }
    }

    /** Unverifiable by design: we don't know the sender's key, and unknown sources are never hop-verified. */
    private fun answer(payload: SystemPayload, from: PeerId = sponsor, target: PeerId = local) =
        TorIncomingEnvelope(sponsorTor, systemEnvelope(payload, from, target))

    private fun ack(packetId: Uuid, type: PacketType = PacketType.BOOTSTRAP) = SystemPayload.PacketAck(packetId, type)

    @Test
    fun ackForOurBootstrap_fromItsUnknownTarget_isAccepted() = routerTest { stores ->
        val (packetId, effect) = deliver(stores) { answer(ack(it)) }

        assertEquals(listOf(packetId), effect.removed, "the request stops being re-sent")
        assertEquals(listOf(sponsor), effect.delivered, "the newcomer side learns it was delivered")
        assertEquals(0, effect.sentBack, "nothing is ever sent back to an unknown device")
    }

    @Test
    fun terminalNack_removesTheRequest_butIsNoDelivery() = routerTest { stores ->
        val (packetId, effect) = deliver(stores) {
            answer(SystemPayload.PacketNack(it, PacketType.BOOTSTRAP, PacketNackReason.DECLINED, reasonText = null))
        }

        assertEquals(listOf(packetId), effect.removed)
        assertEquals(emptyList(), effect.delivered)
    }

    @Test
    fun ackFromAnyoneElse_isDropped() = routerTest { stores ->
        val (_, effect) = deliver(stores) { answer(ack(it), from = stranger) }

        assertEquals(emptyList(), effect.removed)
        assertEquals(emptyList(), effect.delivered)
    }

    @Test
    fun ackTargetedAtSomeoneElse_isDropped() = routerTest { stores ->
        val (_, effect) = deliver(stores) { answer(ack(it), target = stranger) }

        assertEquals(emptyList(), effect.removed)
    }

    @Test
    fun ackForANonBootstrapPacket_isDropped() = routerTest { stores ->
        val (_, effect) = deliver(stores, type = PacketType.MESSAGE) { answer(ack(it, PacketType.MESSAGE)) }

        assertEquals(emptyList(), effect.removed)
    }

    @Test
    fun ackForAnUnknownPacketId_isDropped() = routerTest { stores ->
        val (_, effect) = deliver(stores) { answer(ack(Uuid.random())) }

        assertEquals(emptyList(), effect.removed)
        assertEquals(emptyList(), effect.delivered)
    }
}
