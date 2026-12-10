package org.yapyap.protocol.envelopes

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteReader
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class WireExtensionsTest {
    private fun text(
        replyTo: MessageId? = null,
        threadRoot: MessageId? = null,
        threadName: String? = null,
        attachments: List<DagPayload.Attachment> = emptyList(),
        unknown: List<WireExtension> = emptyList(),
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("author-account"),
        authorDeviceId = PeerId("author-device"),
        prevIds = listOf(MessageId(Uuid.random())),
        createdAt = epochSeconds(1_700_000_042L),
        text = "hello",
        attachments = attachments,
        replyTo = replyTo,
        threadRoot = threadRoot,
        threadName = threadName,
        unknownExtensions = unknown,
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
    )

    private fun attachment(pixelSize: DagPayload.PixelSize? = null, unknown: List<WireExtension> = emptyList()) =
        DagPayload.Attachment(
            fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
            fileName = "photo.png",
            mimeType = "image/png",
            totalBytes = 1234L,
            pixelSize = pixelSize,
            unknownExtensions = unknown,
        )

    /** The encoded block of [entries], as a writer of a newer version would put it on the wire. */
    private fun block(vararg entries: Pair<Int, ByteArray>): ByteArray {
        val writer = ByteWriter(64)
        writer.writeShort(entries.size)
        entries.forEach { (tag, value) ->
            writer.writeShort(tag)
            writer.writeShort(value.size)
            writer.writeBytes(value)
        }
        return writer.toByteArray()
    }

    @Test
    fun text_replyAndThread_roundTrip() {
        val original = text(
            replyTo = MessageId(Uuid.random()),
            threadRoot = MessageId(Uuid.random()),
            threadName = "Release plan ✨",
        )
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun text_noExtensions_decodesNullFields() {
        val decoded = decodeNode<DagPayload.Text>(text().encode())
        assertNull(decoded.replyTo)
        assertNull(decoded.threadRoot)
        assertNull(decoded.threadName)
        assertEquals(emptyList(), decoded.unknownExtensions)
    }

    @Test
    fun text_unknownTags_surviveDecodeAndEncodeByteForByte() {
        // A newer writer's fields this version does not know: kept, so the signed bytes stay the same.
        val original = text(
            replyTo = MessageId(Uuid.random()),
            unknown = listOf(WireExtension(7, byteArrayOf(9, 8, 7)), WireExtension(40_000, ByteArray(0))),
        )
        val bytes = original.encode()
        val decoded = decodeNode<DagPayload.Text>(bytes)
        assertEquals(original.unknownExtensions, decoded.unknownExtensions)
        assertContentEquals(bytes, decoded.encode())
        assertContentEquals(original.encodeForAuthorSigning(), decoded.encodeForAuthorSigning())
    }

    @Test
    fun text_unknownTagUsingAKnownTag_isRejected() {
        assertFailsWith<IllegalArgumentException> {
            text(unknown = listOf(WireExtension(DagPayload.Text.TAG_REPLY_TO, ByteArray(16))))
        }
    }

    @Test
    fun text_threadNameWithoutThreadRoot_isRejected() {
        assertFailsWith<IllegalArgumentException> { text(threadName = "orphan name") }
    }

    @Test
    fun text_threadNameTooLong_isRejected() {
        assertFailsWith<IllegalArgumentException> {
            text(threadRoot = MessageId(Uuid.random()), threadName = "x".repeat(MAX_THREAD_NAME_CHARS + 1))
        }
    }

    @Test
    fun text_extensionBytesFor_matchesTheEncoderOutput() {
        val plain = text()
        val linked = plain.copy(
            replyTo = MessageId(Uuid.random()),
            threadRoot = MessageId(Uuid.random()),
            threadName = "naming",
        )
        assertEquals(
            linked.encode().size - plain.encode().size,
            DagPayload.Text.extensionBytesFor(linked.replyTo, linked.threadRoot, linked.threadName),
        )
    }

    @Test
    fun read_descendingTags_isRejected() {
        val reader = ByteReader(block(2 to ByteArray(0), 1 to ByteArray(0)))
        assertFailsWith<IllegalArgumentException> { WireExtensions.read(reader) }
    }

    @Test
    fun read_duplicateTags_isRejected() {
        val reader = ByteReader(block(3 to ByteArray(0), 3 to ByteArray(0)))
        assertFailsWith<IllegalArgumentException> { WireExtensions.read(reader) }
    }

    @Test
    fun read_lengthPastTheEnd_isRejectedBeforeAllocating() {
        val writer = ByteWriter(16)
        writer.writeShort(1)
        writer.writeShort(5)
        writer.writeShort(0xffff)
        writer.writeBytes(byteArrayOf(1, 2))
        assertFailsWith<IllegalArgumentException> { WireExtensions.read(ByteReader(writer.toByteArray())) }
    }

    @Test
    fun read_countPastTheEnd_isRejected() {
        val writer = ByteWriter(4)
        writer.writeShort(1000)
        assertFailsWith<IllegalArgumentException> { WireExtensions.read(ByteReader(writer.toByteArray())) }
    }

    @Test
    fun write_duplicateTag_isRejected() {
        assertFailsWith<IllegalArgumentException> {
            WireExtensions.write(
                ByteWriter(16),
                listOf(WireExtension(1, ByteArray(0))),
                listOf(WireExtension(1, ByteArray(0)))
            )
        }
    }

    @Test
    fun attachment_pixelSize_roundTrips() {
        val original = text(attachments = listOf(attachment(DagPayload.PixelSize(1920, 1080)), attachment()))
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun attachment_unknownTags_roundTripByteForByte() {
        val original = text(
            attachments = listOf(attachment(DagPayload.PixelSize(640, 480), listOf(WireExtension(9, byteArrayOf(1))))),
        )
        val bytes = original.encode()
        assertContentEquals(bytes, decodeNode<DagPayload.Text>(bytes).encode())
    }

    @Test
    fun attachment_encodedSizeFor_matchesTheEncoderOutput() {
        listOf(null, DagPayload.PixelSize(3, 4)).forEach { size ->
            val a = attachment(size)
            val writer = ByteWriter(256)
            a.encode(writer)
            assertEquals(writer.toByteArray().size, a.encodedSize())
            assertEquals(a.encodedSize(), DagPayload.Attachment.encodedSizeFor(a.fileName, a.mimeType, size != null))
        }
    }

    @Test
    fun attachment_pixelSizeOfTheWrongLength_isRejected() {
        val writer = ByteWriter(256)
        writer.writeString("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
        writer.writeString("a.png")
        writer.writeNullableString(null)
        writer.writeLong(1L)
        writer.writeBytes(block(DagPayload.Attachment.TAG_PIXEL_SIZE to byteArrayOf(0, 0, 0, 1)))
        assertFailsWith<IllegalArgumentException> { DagPayload.Attachment.decode(ByteReader(writer.toByteArray())) }
    }

    @Test
    fun pixelSize_zeroEdge_isRejected() {
        assertFailsWith<IllegalArgumentException> { DagPayload.PixelSize(0, 10) }
    }

    @Test
    fun writeTrailing_noEntries_writesNothing() {
        val writer = ByteWriter(8)

        WireExtensions.writeTrailing(writer, emptyList(), emptyList())

        assertEquals(0, writer.toByteArray().size)
    }

    @Test
    fun writeTrailing_withEntries_writesTheBlockAndReadTrailingReturnsThem() {
        val entries = listOf(WireExtension(1, byteArrayOf(5)), WireExtension(9, byteArrayOf()))
        val writer = ByteWriter(16)

        WireExtensions.writeTrailing(writer, emptyList(), entries)

        assertEquals(entries, WireExtensions.readTrailing(ByteReader(writer.toByteArray())))
    }

    @Test
    fun readTrailing_exhaustedReader_returnsEmpty() {
        assertEquals(emptyList(), WireExtensions.readTrailing(ByteReader(ByteArray(0))))
    }

    @Test
    fun readTrailing_presentEmptyBlock_fails() {
        assertFailsWith<IllegalArgumentException> {
            WireExtensions.readTrailing(ByteReader(byteArrayOf(0, 0)))
        }
    }
}
