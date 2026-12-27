package org.yapyap.routing.router

import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.TorIncomingEnvelope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** An envelope as it lies in an outbox or arrives from a transport; the signature is not a real one. */
internal fun testEnvelope(
    source: PeerId,
    target: PeerId,
    type: PacketType = PacketType.MESSAGE,
    packetId: Uuid = Uuid.random(),
    createdAt: Instant = epochSeconds(10_000),
    lifetime: Duration = 1.hours,
    routingHeader: ByteArray = byteArrayOf(1, 2, 3),
    content: ByteArray = ByteArray(0),
    dispositionRequested: Boolean = true,
): BinaryEnvelope = BinaryEnvelope(
    packetId = packetId,
    packetType = type,
    dispositionRequested = dispositionRequested,
    createdAt = createdAt,
    expiresAt = createdAt + lifetime,
    source = source,
    target = target,
    routingHeader = routingHeader,
    content = content,
    signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
)

/** A SYSTEM packet from [source] to [target] carrying [payload]. */
internal fun systemEnvelope(payload: SystemPayload, source: PeerId, target: PeerId): BinaryEnvelope = testEnvelope(
    source = source,
    target = target,
    type = PacketType.SYSTEM,
    routingHeader = payload.encode(),
    dispositionRequested = false,
)

/** [sent]'s target confirms it, or refuses it with [nack], from [from]. */
internal fun dispositionOf(sent: BinaryEnvelope, from: TorEndpoint, nack: PacketNackReason? = null): TorIncomingEnvelope {
    val payload = if (nack == null) {
        SystemPayload.PacketAck(sent.packetId, sent.packetType)
    } else {
        SystemPayload.PacketNack(sent.packetId, sent.packetType, nack, reasonText = null)
    }
    return TorIncomingEnvelope(from, systemEnvelope(payload, source = sent.target, target = sent.source))
}
