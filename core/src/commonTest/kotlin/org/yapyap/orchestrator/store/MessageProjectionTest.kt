package org.yapyap.orchestrator.store

import org.yapyap.orchestrator.dag.DecodeState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.decodeNode
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class MessageProjectionTest {
    private val roomId = RoomId(Uuid.random())

    private fun text(
        text: String = "hello",
        attachments: List<MessageAttachment> = emptyList(),
        replyTo: MessageId? = null,
        threadRoot: MessageId? = null,
        threadName: String? = null,
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = roomId,
        senderAccountId = AccountId("author-account"),
        authorDeviceId = PeerId("author-device"),
        prevIds = emptyList(),
        createdAt = epochSeconds(1_700_000_042L),
        text = text,
        attachments = attachments,
        replyTo = replyTo,
        threadRoot = threadRoot,
        threadName = threadName,
        authorSignature = byteArrayOf(1, 2, 3),
    )

    private val attachment = MessageAttachment(
        fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        fileName = "a.bin",
        mimeType = null,
        totalBytes = 7L,
    )

    @Test
    fun of_textNode_projectsEveryField() {
        val reply = MessageId(Uuid.random())
        val root = MessageId(Uuid.random())
        val node = text("zażółć", listOf(attachment), replyTo = reply, threadRoot = root, threadName = "plans")

        val projection = MessageProjection.of(decodeNode<DagPayload.Text>(node.encode()))

        assertEquals(
            MessageProjection(DecodeState.DECODED, "zażółć", reply, root, "plans", listOf(attachment), null, null),
            projection,
        )
    }

    @Test
    fun of_plainText_hasNoReplyThreadOrAttachments() {
        val projection = MessageProjection.of(text("hi"))

        assertEquals("hi", projection.bodyText)
        assertNull(projection.replyTo)
        assertNull(projection.threadRoot)
        assertNull(projection.threadName)
        assertEquals(emptyList(), projection.attachments)
    }

    @Test
    fun of_eventNodes_haveNoBodyText() {
        val room = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = byteArrayOf(1),
            authorSignature = byteArrayOf(1),
        )
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = byteArrayOf(1),
            authorSignature = byteArrayOf(1),
        )

        for (node in listOf(room, global)) {
            val projection = MessageProjection.of(node)
            assertEquals(DecodeState.DECODED, projection.decodeState)
            assertNull(projection.bodyText)
            assertEquals(emptyList(), projection.attachments)
        }
    }

    @Test
    fun of_eventOfUnknownKind_isUnreadable() {
        val room = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = byteArrayOf(0x7F, 1),
            authorSignature = byteArrayOf(1),
        )
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = byteArrayOf(0x7F, 1),
            authorSignature = byteArrayOf(1),
        )

        for (node in listOf(room, global)) {
            assertEquals(
                MessageProjection(DecodeState.UNREADABLE, null, null, null, null, emptyList(), null, null),
                MessageProjection.of(node),
                "${node.payloadType}",
            )
        }
    }

    @Test
    fun of_opaqueText_isUnreadableWithNothingProjected() {
        val opaque = DagPayload.decode(text().encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6)))
        assertIs<DagPayload.Opaque>(opaque)

        assertEquals(
            MessageProjection(DecodeState.UNREADABLE, null, null, null, null, emptyList(), null, null),
            MessageProjection.of(opaque),
        )
    }

    @Test
    fun of_reaction_projectsTargetAndKeyWithoutBody() {
        val target = MessageId(Uuid.random())
        val reaction = DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = epochSeconds(1_700_000_042L),
            target = target,
            key = "👍",
            op = MarkOp.ADD,
            authorSignature = byteArrayOf(1, 2, 3),
        )

        assertEquals(
            MessageProjection(DecodeState.DECODED, null, null, null, null, emptyList(), target, "👍"),
            MessageProjection.of(decodeNode<DagPayload.Reaction>(reaction.encode())),
        )
    }

    @Test
    fun of_pin_projectsTargetWithEmptyKeyAndWithoutBody() {
        val target = MessageId(Uuid.random())
        val pin = DagPayload.Pin(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = epochSeconds(1_700_000_042L),
            target = target,
            op = MarkOp.REMOVE,
            authorSignature = byteArrayOf(1, 2, 3),
        )

        assertEquals(
            MessageProjection(DecodeState.DECODED, null, null, null, null, emptyList(), target, ""),
            MessageProjection.of(decodeNode<DagPayload.Pin>(pin.encode())),
        )
    }

    @Test
    fun of_textNode_hasNoMarkTargetOrKey() {
        val projection = MessageProjection.of(text("hi"))

        assertNull(projection.markTarget)
        assertNull(projection.markKey)
    }

    @Test
    fun searchDocument_textNode_holdsBodyThreadNameAndFileNamesJoinedBySpaces() {
        val second = attachment.copy(fileId = FileId("a".repeat(64)), fileName = "b.pdf")
        val projection = MessageProjection.of(
            text("Zażółć", listOf(attachment, second), threadRoot = MessageId(Uuid.random()), threadName = "Plans"),
        )

        assertEquals(SearchDocument("zażólć", "plans", "a.bin b.pdf"), projection.searchDocument)
    }

    @Test
    fun searchDocument_eventsAndOpaqueNodes_haveNone() {
        val opaque = DagPayload.decode(text().encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6)))
        val global = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = AccountId("author-account"),
            authorDeviceId = PeerId("author-device"),
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            eventBytes = byteArrayOf(1),
            authorSignature = byteArrayOf(1),
        )

        assertNull(MessageProjection.of(opaque).searchDocument)
        assertNull(MessageProjection.of(global).searchDocument)
    }
}
