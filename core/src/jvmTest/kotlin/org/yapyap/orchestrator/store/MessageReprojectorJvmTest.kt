package org.yapyap.orchestrator.store

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.DecodeState
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedRoom
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/** The reprojector against a real database: stale rows are rewritten from their bytes, everything else is left alone. */
class MessageReprojectorJvmTest {
    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val roomId = RoomId(Uuid.random())

    private fun openDb(): YapYapDatabase {
        connection = openMemoryDatabase()
        return connection!!.database.also { seedRoom(it, roomId, name = "reproject") }
    }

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
    ) = DagPayload.Text(
        messageId = messageId,
        roomId = roomId,
        senderAccountId = FixtureAccountId,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(1L),
        text = text,
        attachments = attachments,
        threadRoot = threadRoot,
        authorSignature = byteArrayOf(1, 2, 3),
    )

    private suspend fun store(db: YapYapDatabase, node: DagPayload) {
        DefaultMessageRepository(db).insert(node, false, true, VerificationState.VERIFIED)
    }

    /** Makes the row look as if older projection code (or none) wrote it. */
    private fun makeStale(db: YapYapDatabase, id: MessageId, version: Long = 0) {
        connection!!.driver.execute(
            null,
            "UPDATE messages SET projection_version = $version, body_text = NULL, thread_root = NULL, " +
                    "thread_name = NULL, reply_to = NULL, decode_state = 'UNREADABLE' WHERE message_id = '${id.value.toHexString()}'",
            0,
        )
    }

    private fun reprojector(db: YapYapDatabase) = MessageReprojector(DefaultMessageRepository(db))

    @Test
    fun run_staleRow_isRewrittenFromItsBytes_andAttachmentsReplaced() = runTest {
        val db = openDb()
        val root = MessageId(Uuid.random())
        val node = text("hello", listOf(attachment("a.txt")), threadRoot = root)
        store(db, node)
        makeStale(db, node.messageId)
        db.messageQueries.deleteMessageAttachments(node.messageId)
        db.messageQueries.insertMessageAttachment(node.messageId, attachment("x").fileId, "wrong-name", null, 99L)

        assertEquals(1, reprojector(db).run())

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(CURRENT_PROJECTION_VERSION.toLong(), row.projection_version)
        assertEquals(DecodeState.DECODED, row.decode_state)
        assertEquals("hello", row.body_text)
        assertEquals(root, row.thread_root)
        assertEquals(attachment("a.txt"), DefaultMessageRepository(db).findFileAttachment(attachment("a.txt").fileId))
        assertEquals(1, db.messageQueries.selectMessageIdsByFileId(attachment("a.txt").fileId).executeAsList().size)
    }

    @Test
    fun run_currentRow_isLeftUntouched() = runTest {
        val db = openDb()
        val node = text("current")
        store(db, node)
        connection!!.driver.execute(null, "UPDATE messages SET body_text = 'marker'", 0)

        assertEquals(0, reprojector(db).run())

        assertEquals("marker", db.messageQueries.selectMessageById(node.messageId).executeAsOne().body_text)
    }

    @Test
    fun run_undecodableRow_isSkippedWithoutLooping_andTheRowsAfterItAreStillRewritten() = runTest {
        val db = openDb()
        val first = text("first", messageId = MessageId(Uuid.parse("00000000-0000-4000-8000-000000000001")))
        val last = text("last", messageId = MessageId(Uuid.parse("ffffffff-0000-4000-8000-000000000001")))
        val broken = text("broken", messageId = MessageId(Uuid.parse("80000000-0000-4000-8000-000000000001")))
        listOf(first, broken, last).forEach { store(db, it); makeStale(db, it.messageId) }
        connection!!.driver.execute(
            null,
            "UPDATE messages SET message_payload = X'0102' WHERE message_id = '${broken.messageId.value.toHexString()}'",
            0,
        )

        assertEquals(2, reprojector(db).run())

        assertEquals("first", db.messageQueries.selectMessageById(first.messageId).executeAsOne().body_text)
        assertEquals("last", db.messageQueries.selectMessageById(last.messageId).executeAsOne().body_text)
        val skipped = db.messageQueries.selectMessageById(broken.messageId).executeAsOne()
        assertEquals(0L, skipped.projection_version)
        assertNull(skipped.body_text)
    }

    @Test
    fun run_rowStoredWithUnsupportedType_getsItsRealPayloadType() = runTest {
        val db = openDb()
        val node = text("readable now")
        store(db, node)
        makeStale(db, node.messageId)
        connection!!.driver.execute(
            null,
            "UPDATE messages SET payload_type = 'UNSUPPORTED' WHERE message_id = '${node.messageId.value.toHexString()}'",
            0,
        )

        reprojector(db).run()

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(DagPayloadType.TEXT, row.payload_type)
    }

    @Test
    fun run_opaqueRowThatNowDecodesAsText_becomesDecoded() = runTest {
        val db = openDb()
        val node = text("readable now")
        // Stored as if an older build could not read it: UNREADABLE at version 0, bytes of a body this build reads.
        store(db, node)
        makeStale(db, node.messageId)

        reprojector(db).run()

        val row = db.messageQueries.selectMessageById(node.messageId).executeAsOne()
        assertEquals(DecodeState.DECODED, row.decode_state)
        assertEquals("readable now", row.body_text)
    }

    @Test
    fun run_rowsStillOpaque_stayUnreadableAtTheCurrentVersion() = runTest {
        val db = openDb()
        val opaque = DagPayload.decode(text("x").encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6)))
        store(db, opaque)
        makeStale(db, opaque.messageId)

        reprojector(db).run()

        val row = db.messageQueries.selectMessageById(opaque.messageId).executeAsOne()
        assertEquals(DecodeState.UNREADABLE, row.decode_state)
        assertEquals(CURRENT_PROJECTION_VERSION.toLong(), row.projection_version)
        assertNull(row.body_text)
    }

    @Test
    fun run_morethanOneBatch_rewritesEveryRow() = runTest {
        val db = openDb()
        val count = MessageReprojector.BATCH_SIZE * 2 + 1
        val nodes = List(count) { text("m$it") }
        nodes.forEach { store(db, it) }
        connection!!.driver.execute(null, "UPDATE messages SET projection_version = 0, body_text = NULL", 0)

        assertEquals(count, reprojector(db).run())

        assertEquals(
            nodes.map { it.text }.toSet(),
            db.messageQueries.selectAllMessagesInRoom(roomId).executeAsList().map { it.body_text }.toSet(),
        )
        assertEquals(0, reprojector(db).run(), "a second scan finds nothing stale")
    }

    @Test
    fun start_scansInTheBackground() = runTest {
        val db = openDb()
        val node = text("later")
        store(db, node)
        makeStale(db, node.messageId)

        reprojector(db).start(this).join()

        assertEquals("later", db.messageQueries.selectMessageById(node.messageId).executeAsOne().body_text)
    }

    @Test
    fun run_rewrittenRows_rebuildTheMarksTable() = runTest {
        val db = openDb()
        val target = text("target")
        val reaction = DagPayload.Reaction(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = listOf(target.messageId),
            createdAt = epochSeconds(2L),
            target = target.messageId,
            key = "up",
            op = MarkOp.ADD,
        )
        store(db, target)
        store(db, reaction)
        connection!!.driver.execute(null, "DELETE FROM message_reactions", 0)
        makeStale(db, reaction.messageId)
        connection!!.driver.execute(null, "UPDATE messages SET mark_target = NULL, mark_key = NULL", 0)

        reprojector(db).run()

        assertEquals(1L, countMarkRows())
    }

    private fun countMarkRows(): Long = connection!!.driver.executeQuery(
        null,
        "SELECT count(*) FROM message_reactions",
        { cursor ->
            app.cash.sqldelight.db.QueryResult.Value(
                if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L
            )
        },
        0,
    ).value
}
