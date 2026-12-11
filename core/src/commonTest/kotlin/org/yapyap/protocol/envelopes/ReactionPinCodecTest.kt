package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid

class ReactionPinCodecTest {
    private val signature = byteArrayOf(0x0a, 0x0b, 0x0c)
    private val account = AccountId("author-account")
    private val device = PeerId("author-device")
    private val at = epochSeconds(1_700_000_042L)
    private val parent = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c1"))
    private val messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c7"))
    private val roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000c8"))
    private val target = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000d1"))
    private val unknown = listOf(WireExtension(7, byteArrayOf(1, 2)), WireExtension(9, byteArrayOf()))

    private fun reaction(
        op: MarkOp,
        signed: Boolean = true,
        key: String = "👍",
        extensions: List<WireExtension> = emptyList(),
    ) = DagPayload.Reaction(
        messageId = messageId,
        roomId = roomId,
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        target = target,
        key = key,
        op = op,
        unknownExtensions = extensions,
        authorSignature = if (signed) signature else null,
    )

    private fun pin(
        op: MarkOp,
        signed: Boolean = true,
        extensions: List<WireExtension> = emptyList(),
    ) = DagPayload.Pin(
        messageId = messageId,
        roomId = roomId,
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        target = target,
        op = op,
        unknownExtensions = extensions,
        authorSignature = if (signed) signature else null,
    )

    @Test
    fun reaction_allOpsSignedAndUnsigned_encodeDecode_roundTrip() {
        for (op in MarkOp.entries) {
            for (signed in listOf(true, false)) {
                val node = reaction(op, signed)
                val decoded = decodeNode<DagPayload.Reaction>(node.encode())

                assertEquals(node, decoded, "$op signed=$signed")
                assertEquals(node.hashCode(), decoded.hashCode(), "$op signed=$signed")
                assertContentEquals(node.encode(), decoded.encode(), "$op signed=$signed re-encodes")
                assertContentEquals(node.encode(), DagPayload.decode(decoded.encode()).encode(), "$op signed=$signed")
            }
        }
    }

    @Test
    fun pin_allOpsSignedAndUnsigned_encodeDecode_roundTrip() {
        for (op in MarkOp.entries) {
            for (signed in listOf(true, false)) {
                val node = pin(op, signed)
                val decoded = decodeNode<DagPayload.Pin>(node.encode())

                assertEquals(node, decoded, "$op signed=$signed")
                assertEquals(node.hashCode(), decoded.hashCode(), "$op signed=$signed")
                assertContentEquals(node.encode(), decoded.encode(), "$op signed=$signed re-encodes")
                assertContentEquals(node.encode(), DagPayload.decode(decoded.encode()).encode(), "$op signed=$signed")
            }
        }
    }

    @Test
    fun reaction_signedBytes_ofDecodedNode_equalsCanonicalSigningBytes() {
        for (op in MarkOp.entries) {
            val node = reaction(op)
            val bytes = node.encode()
            val decoded = DagPayload.decode(bytes)

            assertContentEquals(node.encodeForAuthorSigning(), decoded.signedBytes(), "$op")
        }
    }

    @Test
    fun pin_signedBytes_ofDecodedNode_equalsCanonicalSigningBytes() {
        for (op in MarkOp.entries) {
            val node = pin(op)
            val decoded = DagPayload.decode(node.encode())

            assertContentEquals(node.encodeForAuthorSigning(), decoded.signedBytes(), "$op")
        }
    }

    @Test
    fun reaction_unknownExtensions_surviveDecodeAndEncodeByteForByte() {
        val node = reaction(MarkOp.ADD, extensions = unknown)
        val bytes = node.encode()
        val decoded = decodeNode<DagPayload.Reaction>(bytes)

        assertEquals(unknown, decoded.unknownExtensions)
        assertContentEquals(bytes, decoded.encode())
        assertContentEquals(node.encodeForAuthorSigning(), decoded.encodeForAuthorSigning())
    }

    @Test
    fun pin_unknownExtensions_surviveDecodeAndEncodeByteForByte() {
        val node = pin(MarkOp.REMOVE, extensions = unknown)
        val bytes = node.encode()
        val decoded = decodeNode<DagPayload.Pin>(bytes)

        assertEquals(unknown, decoded.unknownExtensions)
        assertContentEquals(bytes, decoded.encode())
        assertContentEquals(node.encodeForAuthorSigning(), decoded.encodeForAuthorSigning())
    }

    @Test
    fun reaction_unknownBodyVersion_decodesToOpaqueFoldIrrelevant() {
        val node = reaction(MarkOp.ADD)
        val bytes = node.encodeNode(bodyVersion = 2, body = node.bodyBytes())

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(DagPayloadType.REACTION, decoded.payloadType)
        assertEquals(false, decoded.foldRelevant)
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun pin_unknownBodyVersion_decodesToOpaqueFoldRelevant() {
        val node = pin(MarkOp.ADD)
        val bytes = node.encodeNode(bodyVersion = 2, body = node.bodyBytes())

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(DagPayloadType.PIN, decoded.payloadType)
        assertEquals(true, decoded.foldRelevant)
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun reaction_blankKey_failsAtConstruction() {
        assertFailsWith<IllegalArgumentException> { reaction(MarkOp.ADD, key = "") }
        assertFailsWith<IllegalArgumentException> { reaction(MarkOp.ADD, key = "   ") }
    }

    @Test
    fun reaction_sixtyFiveByteKey_failsAtConstruction() {
        assertFailsWith<IllegalArgumentException> { reaction(MarkOp.ADD, key = "a".repeat(65)) }
    }

    @Test
    fun reaction_sixtyFourByteKey_constructs() {
        assertEquals("a".repeat(64), reaction(MarkOp.ADD, key = "a".repeat(64)).key)
    }

    @Test
    fun reaction_keyBoundIsCountedInUtf8Bytes_notChars() {
        assertFailsWith<IllegalArgumentException> { reaction(MarkOp.ADD, key = "é".repeat(33)) }
        assertEquals("é".repeat(32), reaction(MarkOp.ADD, key = "é".repeat(32)).key)
    }
}
