package org.yapyap.transport

import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.MessageHeader
import org.yapyap.testfixtures.epochSeconds
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/** A well-formed, unsigned MESSAGE envelope with a fresh packet id, for tests that move envelopes. */
internal fun testEnvelope(
    content: ByteArray = byteArrayOf(1),
    source: PeerId = PeerId("0".repeat(64)),
    target: PeerId = PeerId("1".repeat(64)),
    dispositionRequested: Boolean = true,
): BinaryEnvelope = BinaryEnvelope(
    packetId = Uuid.random(),
    packetType = PacketType.MESSAGE,
    dispositionRequested = dispositionRequested,
    createdAt = epochSeconds(1_700_000_000L),
    expiresAt = epochSeconds(1_700_000_000L) + 1.hours,
    source = source,
    target = target,
    routingHeader = MessageHeader(origin = source, finalTarget = target).encode(),
    content = content,
    signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES),
)
