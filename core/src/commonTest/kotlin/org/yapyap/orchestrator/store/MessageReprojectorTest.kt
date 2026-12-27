package org.yapyap.orchestrator.store

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.DecodeState
import org.yapyap.persistence.ChatWorld
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.encodeNode
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** The reprojector against a real database: stale rows are rewritten from their bytes, everything else is left alone. */
class MessageReprojectorTest {
    private val world = ChatWorld()
    private val db = world.database
    private val messages = world.messages
    private val roomId = world.room

    @AfterTest
    fun closeDb() = world.close()

    private fun attachment(name: String) = MessageAttachment(
        fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"),
        fileName = name,
        mimeType = "text/plain",
        totalBytes = 3L,
    )

    private fun text(
        text: String,
        attachments: List<MessageAttachment> = emptyList(),
        threadRoot: MessageId? = null,
        messageId: MessageId = MessageId(Uuid.random()),
    ) = world.text(body = text, attachments = attachments, threadRoot = threadRoot, id = messageId)

    /** Makes the row look as if older projection code (or none) wrote it. */
    private fun makeStale(id: MessageId, version: Long = 0) {
        world.execute(
            "UPDATE messages SET projection_version = $version, body_text = NULL, thread_root = NULL, " +
                    "thread_name = NULL, reply_to = NULL, decode_state = 'UNREADABLE' WHERE message_id = '${id.value.toHexString()}'",
        )
    }

    private fun reprojector() = MessageReprojector(messages)

    @Test
    fun run_staleRow_isRewrittenFromItsBytes_andAttachmentsReplaced() = runTest {
        val root = MessageId(Uuid.random())
        val node = text("hello", listOf(attachment("a.txt")), threadRoot = root)
        world.store(node)
        makeStale(node.messageId)
        db.messageQueries.deleteMessageAttachments(node.messageId)
        db.messageQueries.insertMessageAttachment(node.messageId, attachment("x").fileId, "wrong-name", null, 99L)

        assertEquals(1, reprojector().run())

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(CURRENT_PROJECTION_VERSION.toLong(), row.projection_version)
        assertEquals(DecodeState.DECODED, row.decode_state)
        assertEquals("hello", row.body_text)
        assertEquals(root, row.thread_root)
        assertEquals(attachment("a.txt"), messages.findFileAttachment(attachment("a.txt").fileId))
        assertEquals(1, db.messageQueries.selectMessageIdsByFileId(attachment("a.txt").fileId).executeAsList().size)
    }

    @Test
    fun run_currentRow_isLeftUntouched() = runTest {
        val node = text("current")
        world.store(node)
        world.execute("UPDATE messages SET body_text = 'marker'")

        assertEquals(0, reprojector().run())

        assertEquals("marker", db.messageQueries.selectMessageById(node.messageId).executeAsOne().body_text)
    }

    @Test
    fun run_undecodableRow_isSkippedWithoutLooping_andTheRowsAfterItAreStillRewritten() = runTest {
        val first = text("first", messageId = MessageId(Uuid.parse("00000000-0000-4000-8000-000000000001")))
        val last = text("last", messageId = MessageId(Uuid.parse("ffffffff-0000-4000-8000-000000000001")))
        val broken = text("broken", messageId = MessageId(Uuid.parse("80000000-0000-4000-8000-000000000001")))
        listOf(first, broken, last).forEach { world.store(it); makeStale(it.messageId) }
        world.execute(
            "UPDATE messages SET message_payload = X'0102' WHERE message_id = '${broken.messageId.value.toHexString()}'",
        )

        assertEquals(2, reprojector().run())

        assertEquals("first", db.messageQueries.selectMessageById(first.messageId).executeAsOne().body_text)
        assertEquals("last", db.messageQueries.selectMessageById(last.messageId).executeAsOne().body_text)
        val skipped = db.messageQueries.selectMessageById(broken.messageId).executeAsOne()
        assertEquals(0L, skipped.projection_version)
        assertNull(skipped.body_text)
    }

    @Test
    fun run_rowStoredWithUnsupportedType_getsItsRealPayloadType() = runTest {
        val node = text("readable now")
        world.store(node)
        makeStale(node.messageId)
        world.execute(
            "UPDATE messages SET payload_type = 'UNSUPPORTED' WHERE message_id = '${node.messageId.value.toHexString()}'",
        )

        reprojector().run()

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(DagPayloadType.TEXT, row.payload_type)
    }

    @Test
    fun run_opaqueRowThatNowDecodesAsText_becomesDecoded() = runTest {
        val node = text("readable now")
        // Stored as if an older build could not read it: UNREADABLE at version 0, bytes of a body this build reads.
        world.store(node)
        makeStale(node.messageId)

        reprojector().run()

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(DecodeState.DECODED, row.decode_state)
        assertEquals("readable now", row.body_text)
    }

    @Test
    fun run_rowsStillOpaque_stayUnreadableAtTheCurrentVersion() = runTest {
        val opaque = DagPayload.decode(text("x").encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6)))
        world.store(opaque)
        makeStale(opaque.messageId)

        reprojector().run()

        val row = db.messageQueries.selectMessageById(opaque.messageId).executeAsOne()
        assertEquals(DecodeState.UNREADABLE, row.decode_state)
        assertEquals(CURRENT_PROJECTION_VERSION.toLong(), row.projection_version)
        assertNull(row.body_text)
    }

    @Test
    fun run_morethanOneBatch_rewritesEveryRow() = runTest {
        val count = MessageReprojector.BATCH_SIZE * 2 + 1
        val nodes = List(count) { text("m$it") }
        nodes.forEach { world.store(it) }
        world.execute("UPDATE messages SET projection_version = 0, body_text = NULL")

        assertEquals(count, reprojector().run())

        assertEquals(
            nodes.map { it.text }.toSet(),
            db.messageQueries.selectAllMessagesInRoom(roomId).executeAsList().map { it.body_text }.toSet(),
        )
        assertEquals(0, reprojector().run(), "a second scan finds nothing stale")
    }

    @Test
    fun start_scansInTheBackground() = runTest {
        val node = text("later")
        world.store(node)
        makeStale(node.messageId)

        reprojector().start(this).join()

        assertEquals("later", db.messageQueries.selectMessageById(node.messageId).executeAsOne().body_text)
    }

    @Test
    fun run_rewrittenRows_rebuildTheMarksTable() = runTest {
        val target = text("target")
        val reaction = world.reaction(target.messageId, parents = listOf(target.messageId))
        world.store(target)
        world.store(reaction)
        world.execute("DELETE FROM message_reactions")
        makeStale(reaction.messageId)
        world.execute("UPDATE messages SET mark_target = NULL, mark_key = NULL")

        reprojector().run()

        assertEquals(1L, world.number("SELECT count(*) FROM message_reactions"))
    }
}
