package org.yapyap.protocol.envelopes

import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

class BinaryEnvelopeCodecTest {

    private val sampleId = Uuid.random()
    private val source = PeerId("devsourceaaaaaaaaaaaaaaaaaaaaaaaaaa.onion")
    private val target = PeerId("devtargetbbbbbbbbbbbbbbbbbbbbbbbbbb.onion")
    private val signature = ByteArray(BinaryEnvelope.SIGNATURE_BYTES) { it.toByte() }

    private fun envelope(
        packetType: PacketType = PacketType.MESSAGE,
        dispositionRequested: Boolean = true,
        createdAt: Long = 1L,
        expiresAt: Long = 2L,
        routingHeader: ByteArray = byteArrayOf(),
        content: ByteArray = byteArrayOf(),
    ) = BinaryEnvelope(
        packetId = sampleId,
        packetType = packetType,
        dispositionRequested = dispositionRequested,
        createdAt = epochSeconds(createdAt),
        expiresAt = epochSeconds(expiresAt),
        source = source,
        target = target,
        routingHeader = routingHeader,
        content = content,
        signature = signature,
    )

    @Test
    fun encode_decode_roundTrips() = assertRoundTrips(
        BinaryEnvelope::encode,
        BinaryEnvelope::decode,
        "empty payload" to envelope(createdAt = 100L, expiresAt = 200L),
        "disposition not requested" to envelope(dispositionRequested = false, routingHeader = byteArrayOf(1, 2)),
        "non-empty payload" to envelope(
            packetType = PacketType.FILE,
            createdAt = 0L,
            expiresAt = 0L,
            routingHeader = byteArrayOf(0x00, 0x7f),
            content = byteArrayOf(0x00, 0x7f, 0xff.toByte()),
        ),
    ) { expected, actual, case ->
        assertEquals(expected.packetId, actual.packetId, case)
        assertEquals(expected.packetType, actual.packetType, case)
        assertEquals(expected.dispositionRequested, actual.dispositionRequested, case)
        assertEquals(expected.createdAt, actual.createdAt, case)
        assertEquals(expected.expiresAt, actual.expiresAt, case)
        assertEquals(expected.source, actual.source, case)
        assertEquals(expected.target, actual.target, case)
        assertContentEquals(expected.routingHeader, actual.routingHeader, case)
        assertContentEquals(expected.content, actual.content, case)
        assertContentEquals(expected.signature, actual.signature, case)
    }

    @Test
    fun init_rejectsExpiresBeforeCreated() {
        assertFailsWith<IllegalArgumentException> { envelope(createdAt = 10L, expiresAt = 9L) }
    }

    @Test
    fun decode_rejectsBadMagicVersionAndTrailingBytes() {
        val good = envelope(routingHeader = byteArrayOf(1), content = byteArrayOf(1)).encode()

        assertEveryRefused(
            "bad magic" to { BinaryEnvelope.decode(good.copyOf().also { it[0] = 0x00 }) },
            "unsupported version" to { BinaryEnvelope.decode(good.copyOf().also { it[4] = 1 }) },
            "trailing byte" to { BinaryEnvelope.decode(good + byteArrayOf(0x00)) },
        )
    }

    @Test
    fun decode_rejectsTruncatedBuffer() = assertEveryTruncationRefused(
        envelope(routingHeader = byteArrayOf(1, 2, 3), content = byteArrayOf(1, 2, 3)).encode(),
        BinaryEnvelope::decode,
    )
}
