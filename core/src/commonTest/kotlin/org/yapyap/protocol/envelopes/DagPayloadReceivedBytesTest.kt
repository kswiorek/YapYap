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
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

class DagPayloadReceivedBytesTest {
    private val signature = byteArrayOf(0x0a, 0x0b, 0x0c)
    private val replyTarget = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000a1"))
    private val threadRoot = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000a2"))

    private fun text(threadName: String? = null) = DagPayload.Text(
        messageId = MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000b1")),
        roomId = RoomId(Uuid.parse("00000000-0000-0000-0000-0000000000b2")),
        senderAccountId = AccountId("author-account"),
        authorDeviceId = PeerId("author-device"),
        prevIds = listOf(MessageId(Uuid.parse("00000000-0000-0000-0000-0000000000b3"))),
        createdAt = epochSeconds(1_700_000_042L),
        text = "hello",
        replyTo = replyTarget,
        threadRoot = threadRoot,
        threadName = threadName,
        authorSignature = signature,
    )

    /** Bytes of a thread-named message whose name holds invalid UTF-8, which the current encoder would write as U+FFFD. */
    private fun nonCanonicalBytes(): ByteArray {
        val bytes = text(threadName = "~~~").encode()
        val start = bytes.indexOfSubsequence("~~~".encodeToByteArray())
        repeat(3) { bytes[start + it] = 0xFF.toByte() }
        return bytes
    }

    private fun ByteArray.indexOfSubsequence(part: ByteArray): Int =
        (0..size - part.size).first { at -> part.indices.all { this[at + it] == part[it] } }

    private fun signatureFieldSize(): Int =
        ByteWriter(8).also { it.writeNullableByteArray(signature) }.toByteArray().size

    @Test
    fun decode_nonCanonicalBytes_encodeReturnsReceivedBytes() {
        val received = nonCanonicalBytes()
        val decoded = DagPayload.decode(received)

        assertContentEquals(received, decoded.encode())
    }

    @Test
    fun decode_inputArrayMutatedAfterwards_encodeStillReturnsReceivedBytes() {
        val received = nonCanonicalBytes()
        val expected = received.copyOf()
        val decoded = DagPayload.decode(received)
        received[0] = 0x7f

        assertContentEquals(expected, decoded.encode())
    }

    @Test
    fun copy_ofDecodedNode_encodesWithCurrentCodec() {
        val received = nonCanonicalBytes()
        val decoded = decodeNode<DagPayload.Text>(received)

        val copied = decoded.copy()

        assertFalse(received.contentEquals(copied.encode()))
        assertContentEquals(decoded.copy().encodeForAuthorSigning(), copied.signedBytes())
    }

    @Test
    fun withSignature_onDecodedNode_dropsReceivedBytes() {
        val decoded = decodeNode<DagPayload.Text>(nonCanonicalBytes())
        val resigned = decoded.withSignature(byteArrayOf(0x01))

        assertContentEquals(resigned.encodeForAuthorSigning(), resigned.signedBytes())
        assertFalse(decoded.signedBytes().contentEquals(resigned.signedBytes()))
    }

    @Test
    fun equals_decodedAndLocallyBuiltWithSameFields_areEqual() {
        val built = text(threadName = "Plan")

        assertEquals(built, decodeNode<DagPayload.Text>(built.encode()))
        assertEquals(built.hashCode(), decodeNode<DagPayload.Text>(built.encode()).hashCode())
    }

    @Test
    fun signedBytes_decodedText_isReceivedPrefixBeforeSignature() {
        val received = nonCanonicalBytes()
        val decoded = DagPayload.decode(received)

        assertContentEquals(received.copyOfRange(0, received.size - signatureFieldSize()), decoded.signedBytes())
    }

    @Test
    fun signedBytes_locallyBuiltNode_equalsEncodeForAuthorSigning() {
        val built = text(threadName = "Plan")

        assertContentEquals(built.encodeForAuthorSigning(), built.signedBytes())
    }

    @Test
    fun signedBytes_decodedCanonicalNode_matchesLocalSigningInput() {
        val built = text(threadName = "Plan")

        assertContentEquals(built.encodeForAuthorSigning(), DagPayload.decode(built.encode()).signedBytes())
    }

    @Test
    fun signedBytes_decodedEventNodes_arePrefixBeforeSignature() {
        val common = Triple(AccountId("author-account"), PeerId("author-device"), epochSeconds(1_700_000_042L))
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = common.first,
            authorDeviceId = common.second,
            prevIds = emptyList(),
            createdAt = common.third,
            eventBytes = byteArrayOf(1, 2, 3),
            authorSignature = signature,
        )
        val room = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = common.first,
            authorDeviceId = common.second,
            prevIds = emptyList(),
            createdAt = common.third,
            eventBytes = byteArrayOf(4, 5, 6),
            authorSignature = signature,
        )

        for (node in listOf(global, room)) {
            val bytes = node.encode()
            val decoded = DagPayload.decode(bytes)
            assertContentEquals(bytes, decoded.encode())
            assertContentEquals(bytes.copyOfRange(0, bytes.size - signatureFieldSize()), decoded.signedBytes())
        }
    }
}
