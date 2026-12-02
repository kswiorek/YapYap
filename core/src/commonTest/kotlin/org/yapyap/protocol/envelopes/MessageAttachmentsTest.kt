package org.yapyap.protocol.envelopes

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

class MessageAttachmentsTest {
    private val authorDeviceId = PeerId("author-device")
    private val authorAccountId = AccountId("author-account")

    private fun text(
        attachments: List<DagPayload.Attachment> = emptyList(),
        text: String = "hello",
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = authorAccountId,
        authorDeviceId = authorDeviceId,
        prevIds = emptyList(),
        createdAt = epochSeconds(1_700_000_042L),
        text = text,
        attachments = attachments,
        authorSignature = byteArrayOf(0x01, 0x02, 0x03),
    )

    private fun attachment(i: Int) = DagPayload.Attachment(
        fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        fileName = "file-$i.bin",
        mimeType = "application/octet-stream",
        totalBytes = 100L + i,
    )

    @Test
    fun roundTrip_zeroAttachments() {
        val original = text(emptyList())
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun roundTrip_oneAttachment() {
        val original = text(listOf(attachment(0)))
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun roundTrip_moreAttachmentsThanTheOldCountLimit() {
        // The frame budget bounds a message, not a count: a list beyond the removed 16-entry
        // limit still round-trips as long as its encoded size fits.
        val list = (0 until 40).map { attachment(it) }
        val original = text(list)
        assertEquals(original, decodeNode<DagPayload.Text>(original.encode()))
    }

    @Test
    fun encodedSizeFor_matchesTheEncoderOutput() {
        // `encodedSizeFor` is the send-side estimate: it must match what the encoder writes.
        val attachment = attachment(0)
        val alone = text(listOf(attachment))
        val withoutAttachment = text(emptyList())
        assertEquals(
            attachment.encodedSize(),
            alone.encode().size - withoutAttachment.encode().size,
            "encodedSizeFor must match the encoder's output",
        )
        assertEquals(
            DagPayload.Attachment.encodedSizeFor(attachment.fileName, attachment.mimeType, hasPixelSize = false),
            attachment.encodedSize(),
        )
    }

    @Test
    fun decode_rejectsACountWhoseMinimumSizeExceedsTheRemainingBytes() {
        // No signature, so the frame ends right after the 4-byte count and its null marker.
        val original = text(emptyList()).copy(authorSignature = null)
        val bytes = original.encode()
        val countOffset = bytes.size - 5
        val claimed = 1_000
        bytes[countOffset] = (claimed ushr 24).toByte()
        bytes[countOffset + 1] = (claimed ushr 16).toByte()
        bytes[countOffset + 2] = (claimed ushr 8).toByte()
        bytes[countOffset + 3] = claimed.toByte()
        assertFailsWith<IllegalArgumentException> { decodeNode<DagPayload.Text>(bytes) }
    }

    @Test
    fun signature_coversAttachments() = runTest {
        val crypto = DefaultCryptoProvider()
        val keys = crypto.generateSigningKeyPair()
        val base = text(emptyList())
        val withAttachment = text(listOf(attachment(0)))
        // Same header/text, different attachments -> different signing bytes.
        assertFalse(base.encodeForAuthorSigning().contentEquals(withAttachment.encodeForAuthorSigning()))
    }

    @Test
    fun rejects_unknownPayloadFamily() {
        val original = text(emptyList())
        val bytes = original.encode().copyOf()
        // The family is the first byte.
        bytes[0] = 0x7f
        assertFailsWith<IllegalStateException> {
            MessagePayload.decode(bytes)
        }
    }

    @Test
    fun attachment_rejectsBlankFileName() {
        assertFailsWith<IllegalArgumentException> {
            DagPayload.Attachment(
                fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
                fileName = "",
                mimeType = null,
                totalBytes = 1,
            )
        }
    }
}
