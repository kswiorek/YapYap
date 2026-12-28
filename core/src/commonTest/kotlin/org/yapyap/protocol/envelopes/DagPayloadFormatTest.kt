package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.uuid.Uuid

/** The versioned node layout of docs/modules/message-storage.md §2: format version, body versions, bounds. */
class DagPayloadFormatTest {
    private val signature = byteArrayOf(0x0a, 0x0b, 0x0c)
    private val account = AccountId("author-account")
    private val device = PeerId("author-device")
    private val at = epochSeconds(1_700_000_042L)
    private val parent = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c1"))

    private fun text() = DagPayload.Text(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c2")),
        roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000c3")),
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        text = "hello",
        attachments = listOf(
            MessageAttachment(FileId("a".repeat(64)), "cat.png", "image/png", 10L, MediaSize(3, 4)),
        ),
        replyTo = parent,
        threadRoot = parent,
        threadName = "Plan",
        authorSignature = signature,
    )

    private fun globalEvent() = DagPayload.GlobalEvent(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c4")),
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = emptyList(),
        createdAt = at,
        eventBytes = byteArrayOf(1, 2, 3),
        authorSignature = signature,
    )

    private fun roomEvent() = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c5")),
        roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000c6")),
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        eventBytes = byteArrayOf(4, 5, 6),
        authorSignature = signature,
    )

    private fun call() = DagPayload.Call(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000c7")),
        roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000c3")),
        senderAccountId = account,
        authorDeviceId = device,
        prevIds = listOf(parent),
        createdAt = at,
        change = CallChange.JOINED,
        boundary = true,
        authorSignature = signature,
    )

    private fun allTypes(): List<DagPayload> = listOf(text(), globalEvent(), roomEvent())

    private fun signatureFieldSize(): Int =
        ByteWriter(8).also { it.writeNullableByteArray(signature) }.toByteArray().size

    // --- layout

    @Test
    fun encode_newNode_writesFormatVersionOne() {
        for (node in allTypes()) {
            val bytes = node.encode()

            assertEquals(DagPayload.FORMAT_VERSION.toByte(), bytes[1], "${node.payloadType} format version")
            assertEquals(node.payloadType.wireValue, bytes[2], "${node.payloadType} type byte")
        }
    }

    @Test
    fun encodeDecode_roundTripsEveryNodeType() {
        for (node in allTypes()) {
            val decoded = DagPayload.decode(node.encode())

            val type = node.payloadType.name
            assertEquals(node.payloadType, decoded.payloadType, type)
            assertEquals(node.messageId, decoded.messageId, type)
            assertEquals(node.roomId, decoded.roomId, type)
            assertEquals(node.senderAccountId, decoded.senderAccountId, type)
            assertEquals(node.authorDeviceId, decoded.authorDeviceId, type)
            assertEquals(node.prevIds, decoded.prevIds, type)
            assertEquals(node.createdAt, decoded.createdAt, type)
            assertContentEquals(node.authorSignature, decoded.authorSignature, type)
            when (node) {
                is DagPayload.GlobalEvent ->
                    assertContentEquals(node.eventBytes, assertIs<DagPayload.GlobalEvent>(decoded).eventBytes)
                is DagPayload.RoomEvent ->
                    assertContentEquals(node.eventBytes, assertIs<DagPayload.RoomEvent>(decoded).eventBytes)
                else -> assertEquals(node, decoded, type)
            }
            assertContentEquals(node.encode(), decoded.encode())
            assertContentEquals(node.encode(), DagPayload.decode(decoded.encode()).encode())
        }
    }

    @Test
    fun encodeForAuthorSigning_coversEverythingBeforeTheSignature() {
        for (node in allTypes()) {
            val bytes = node.encode()

            assertContentEquals(bytes.copyOfRange(0, bytes.size - signatureFieldSize()), node.encodeForAuthorSigning())
            assertContentEquals(node.encodeForAuthorSigning(), DagPayload.decode(bytes).signedBytes())
        }
    }

    @Test
    fun decode_bodyLengthPrecedesTheBody() {
        val node = globalEvent()
        val bytes = node.encode()
        val body = node.bodyBytes()
        val signedLength = bytes.size - signatureFieldSize()
        val lengthAt = signedLength - body.size - 4

        assertEquals(body.size, ByteReader(bytes.copyOfRange(lengthAt, lengthAt + 4)).readInt())
        assertEquals(DagPayload.CURRENT_BODY_VERSION.toByte(), bytes[lengthAt - 1])
    }

    // --- unknown body versions

    @Test
    fun decode_textWithUnknownBodyVersion_becomesOpaqueWithVerbatimBytes() {
        val node = text()
        val bytes = node.encodeNode(bodyVersion = 2, body = byteArrayOf(9, 8, 7, 6))

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(node.messageId, decoded.messageId)
        assertEquals(node.roomId, decoded.roomId)
        assertEquals(node.senderAccountId, decoded.senderAccountId)
        assertEquals(node.authorDeviceId, decoded.authorDeviceId)
        assertEquals(node.prevIds, decoded.prevIds)
        assertEquals(node.createdAt, decoded.createdAt)
        assertEquals(DagPayloadType.TEXT, decoded.payloadType)
        assertEquals(2, decoded.bodyVersion)
        assertContentEquals(signature, decoded.authorSignature)
        assertContentEquals(bytes, decoded.encode())
        assertContentEquals(bytes.copyOfRange(0, bytes.size - signatureFieldSize()), decoded.signedBytes())
        assertContentEquals(decoded.signedBytes(), decoded.encodeForAuthorSigning())
    }

    @Test
    fun decode_opaqueNode_equalsAnotherDecodeOfTheSameBytes() {
        val bytes = text().encodeNode(bodyVersion = 7, body = byteArrayOf(1))

        assertEquals(DagPayload.decode(bytes), DagPayload.decode(bytes))
        assertEquals(DagPayload.decode(bytes).hashCode(), DagPayload.decode(bytes).hashCode())
    }

    @Test
    fun decode_textWithUnknownBodyVersion_isNotFoldRelevant() {
        val decoded = decodeNode<DagPayload.Opaque>(text().encodeNode(bodyVersion = 2, body = byteArrayOf(1)))

        assertEquals(false, decoded.foldRelevant)
    }

    @Test
    fun decode_eventWithUnknownBodyVersion_becomesFoldRelevantOpaque() {
        for (node in listOf(globalEvent(), roomEvent())) {
            val bytes = node.encodeNode(bodyVersion = 2, body = byteArrayOf(1, 2))

            val decoded = decodeNode<DagPayload.Opaque>(bytes)

            assertEquals(node.payloadType, decoded.payloadType, "${node.payloadType}")
            assertEquals(true, decoded.foldRelevant, "${node.payloadType}")
            assertEquals(2, decoded.bodyVersion)
            assertContentEquals(bytes, decoded.encode())
        }
    }

    @Test
    fun decode_globalEventWithUnknownBodyVersionInARoom_isNotFoldRelevant() {
        val bytes = globalEvent().encodeNode(bodyVersion = 2, body = byteArrayOf(1), inRoom = RoomId(Uuid.random()))

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(DagPayloadType.GLOBAL_EVENT, decoded.payloadType)
        assertEquals(false, decoded.foldRelevant)
    }

    @Test
    fun decode_roomEventWithUnknownBodyVersionInGlobal_isNotFoldRelevant() {
        val bytes = roomEvent().encodeNode(bodyVersion = 2, body = byteArrayOf(1), inRoom = RoomId.GLOBAL)

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(DagPayloadType.ROOM_EVENT, decoded.payloadType)
        assertEquals(false, decoded.foldRelevant)
    }

    @Test
    fun decode_callWithUnknownBodyVersion_becomesOpaqueThatIsNotFoldRelevant() {
        val bytes = call().encodeNode(bodyVersion = 2, body = byteArrayOf(0, 0))

        val decoded = decodeNode<DagPayload.Opaque>(bytes)

        assertEquals(DagPayloadType.CALL, decoded.payloadType)
        assertEquals(false, decoded.foldRelevant)
        assertContentEquals(bytes, decoded.encode())
    }

    @Test
    fun decode_bodyVersionZero_fails() {
        val bytes = text().encodeNode(bodyVersion = 0, body = text().bodyBytes())

        assertFailsWith<IllegalArgumentException> { DagPayload.decode(bytes) }
    }

    @Test
    fun decode_currentBodyVersion_readsTheNode() {
        val node = text()

        val decoded = DagPayload.decode(node.encodeNode(DagPayload.CURRENT_BODY_VERSION, node.bodyBytes()))

        assertEquals(node, decoded)
    }

    // --- format version and type

    @Test
    fun decode_formatVersion_rejectsEveryValueButOne() {
        for (value in 0..255) {
            if (value == DagPayload.FORMAT_VERSION) continue
            val bytes = text().encodeNode(DagPayload.CURRENT_BODY_VERSION, text().bodyBytes(), formatVersion = value)

            assertFailsWith<IllegalArgumentException>("format version $value") { DagPayload.decode(bytes) }
        }
    }

    @Test
    fun decode_unknownTypeByte_becomesFoldRelevantOpaqueWithVerbatimBytes() {
        for (value in listOf(0, 7, 0x10, 0x7F)) {
            val bytes = text().encode().also { it[2] = value.toByte() }

            val decoded = decodeNode<DagPayload.Opaque>(bytes)

            assertEquals(DagPayloadType.UNSUPPORTED, decoded.payloadType, "type $value")
            assertEquals(true, decoded.foldRelevant, "type $value")
            assertContentEquals(bytes, decoded.encode(), "type $value")
            assertContentEquals(
                bytes.copyOfRange(0, bytes.size - signatureFieldSize()),
                decoded.signedBytes(),
                "type $value"
            )
        }
    }

    // --- body length bounds

    @Test
    fun decode_bodyLengthPastTheFrame_failsWithoutAllocating() {
        val node = text()
        val bytes = node.encodeNode(DagPayload.CURRENT_BODY_VERSION, node.bodyBytes(), bodyLength = Int.MAX_VALUE)

        assertFailsWith<IllegalArgumentException> { DagPayload.decode(bytes) }
    }

    @Test
    fun decode_negativeBodyLength_fails() {
        val node = text()
        val bytes = node.encodeNode(DagPayload.CURRENT_BODY_VERSION, node.bodyBytes(), bodyLength = -1)

        assertFailsWith<IllegalArgumentException> { DagPayload.decode(bytes) }
    }

    @Test
    fun decode_bodyLengthShorterThanTheBody_fails() {
        for (node in allTypes()) {
            val body = node.bodyBytes()
            val bytes = node.encodeNode(DagPayload.CURRENT_BODY_VERSION, body, bodyLength = body.size - 1)

            assertFailsWith<IllegalArgumentException>("${node.payloadType}") { DagPayload.decode(bytes) }
        }
    }

    @Test
    fun decode_bodyLengthLongerThanTheBody_fails() {
        // The body decoder must consume exactly bodyLength bytes: the extra byte is not a signature field.
        for (node in allTypes()) {
            val body = node.bodyBytes()
            val bytes = node.encodeNode(DagPayload.CURRENT_BODY_VERSION, body + byteArrayOf(0), withSignature = true)

            assertFailsWith<IllegalArgumentException>("${node.payloadType}") { DagPayload.decode(bytes) }
        }
    }

    @Test
    fun decode_bytesAfterTheSignature_fails() {
        for (node in allTypes()) {
            assertFailsWith<IllegalArgumentException>("${node.payloadType}") {
                DagPayload.decode(node.encode() + byteArrayOf(0))
            }
        }
    }

    @Test
    fun decode_truncatedHeader_fails() {
        val bytes = text().encode()

        for (length in listOf(0, 1, 2, 3, 10, 40)) {
            assertFailsWith<IllegalArgumentException>("length $length") { DagPayload.decode(bytes.copyOf(length)) }
        }
        assertIs<DagPayload.Text>(DagPayload.decode(bytes))
    }
}
