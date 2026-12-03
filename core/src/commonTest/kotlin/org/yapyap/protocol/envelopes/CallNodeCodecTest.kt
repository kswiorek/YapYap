package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

class CallNodeCodecTest {
    private val signature = byteArrayOf(0x0a, 0x0b, 0x0c)
    private val account = AccountId("author-account")
    private val device = PeerId("author-device")
    private val at = epochSeconds(1_700_000_042L)
    private val parent = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c1"))

    private fun call(change: CallChange, boundary: Boolean, signed: Boolean = true) = DagPayload.Call(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c7")),
        roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000c8")),
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        change = change,
        boundary = boundary,
        authorSignature = if (signed) signature else null,
    )

    private fun signatureFieldSize(signed: Boolean): Int =
        ByteWriter(8).also { it.writeNullableByteArray(if (signed) signature else null) }.toByteArray().size

    @Test
    fun call_allChangeAndBoundaryCombinations_encodeDecode_roundTrip() {
        for (change in CallChange.entries) {
            for (boundary in listOf(false, true)) {
                for (signed in listOf(true, false)) {
                    val node = call(change, boundary, signed)
                    val decoded = decodeNode<DagPayload.Call>(node.encode())

                    assertEquals(node, decoded)
                    assertEquals(node.hashCode(), decoded.hashCode())
                    assertContentEquals(node.encode(), decoded.encode())
                    assertContentEquals(
                        node.encode(),
                        DagPayload.decode(decoded.encode()).encode(),
                        "$change boundary=$boundary signed=$signed re-encodes",
                    )
                }
            }
        }
    }

    @Test
    fun call_decode_bodyByteWithUnknownBit_fails() {
        for (unknown in listOf(0x04, 0x08, 0x10, 0x20, 0x40, 0x80.toByte().toInt() and 0xFF, 0xFF)) {
            val node = call(CallChange.JOINED, false)
            val bytes = node.encodeNode(DagPayload.CURRENT_BODY_VERSION, byteArrayOf(unknown.toByte()))

            assertFailsWith<IllegalArgumentException>("flags $unknown") { DagPayload.decode(bytes) }
        }
    }

    @Test
    fun call_decode_unknownBodyVersion_fails() {
        val node = call(CallChange.JOINED, false)
        val bytes = node.encodeNode(bodyVersion = 2, body = node.bodyBytes())

        assertFailsWith<IllegalArgumentException> { DagPayload.decode(bytes) }
    }

    @Test
    fun call_signedBytes_ofDecodedNode_equalsReceivedPrefix() {
        for (change in CallChange.entries) {
            for (boundary in listOf(false, true)) {
                val node = call(change, boundary, signed = true)
                val bytes = node.encode()
                val decoded = DagPayload.decode(bytes)

                assertContentEquals(bytes.copyOfRange(0, bytes.size - signatureFieldSize(true)), decoded.signedBytes())
                assertContentEquals(node.encodeForAuthorSigning(), decoded.signedBytes())
            }
        }
    }
}
