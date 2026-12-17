package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * SQL contract for the attachment metadata mirror (design §12/§19, orchestrator cleanup Point 12):
 * the DAG insert copies `file_name`/`mime_type`/`total_bytes` into `message_attachments`, and the
 * request path reads senders and size from those columns instead of decoding the message payload.
 * The shared fakes mirror this contract; these tests pin the real SQL.
 */
class MessageAttachmentsMetadataJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun fileId(c: Char) = FileId(c.toString().repeat(64))

    private fun attachment(c: Char, name: String, mimeType: String?, totalBytes: Long) =
        MessageAttachment(fileId = fileId(c), fileName = name, mimeType = mimeType, totalBytes = totalBytes)

    private fun text(
        roomId: RoomId,
        sender: AccountId,
        tick: Long,
        attachments: List<MessageAttachment>,
        messageId: MessageId = MessageId(Uuid.random()),
    ): DagPayload.Text = DagPayload.Text(
        messageId = messageId,
        roomId = roomId,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(tick),
        text = "look",
        attachments = attachments,
    )

    private suspend fun DefaultMessageRepository.store(msg: DagPayload.Text) {
        insert(
            msg,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
    }

    @Test
    fun insertMessage_writesAttachmentMetadataColumns() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val roomId = RoomId(Uuid.random())
        seedRoom(db, roomId, name = "attachments")
        val withMime = attachment('a', "photo.jpg", "image/jpeg", 1_024L)
        val withoutMime = attachment('b', "blob.bin", null, 4_096L)
        val msg = text(roomId, FixtureAccountId, 1L, listOf(withMime, withoutMime))

        messages.store(msg)

        assertEquals(listOf(msg.messageId), messages.findMessageIdsByFileId(withMime.fileId))
        // The mirrored columns round-trip, including the nullable mime_type.
        assertEquals(withMime, messages.findFileAttachment(withMime.fileId))
        assertEquals(withoutMime, messages.findFileAttachment(withoutMime.fileId))
        assertEquals(withoutMime.totalBytes, messages.findFileAttachment(withoutMime.fileId)?.totalBytes)
        assertNull(messages.findFileAttachment(fileId('c')), "no row for an unreferenced file")
        assertEquals(listOf(FixtureAccountId), messages.findFileSenders(withMime.fileId))
    }

    @Test
    fun findFileSenders_oneRowPerSender_orderedByEarliestMessage() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val roomId = RoomId(Uuid.random())
        seedRoom(db, roomId, name = "senders")
        // Sender ids whose lexicographic order contradicts chronology (a-late < m-mid < z-early),
        // and an insertion order that contradicts both: only the SQL ORDER BY yields the expected list.
        val early = AccountId("z-early")
        val mid = AccountId("m-mid")
        val late = AccountId("a-late")
        val shared = attachment('d', "shared.bin", "application/octet-stream", 10L)
        val midCopy = attachment('d', "mid.bin", "application/x-mid", 20L)
        val laterCopy = attachment('d', "later.bin", "application/x-later", 999L)
        // Every non-earliest row is distinguishable, so "the earliest message's metadata wins" is
        // observable (a query without ORDER BY returns whichever attachment row it happens to hit).
        val earliest = text(roomId, early, 1L, listOf(shared))
        val middle = text(roomId, mid, 2L, listOf(midCopy))
        val latest = text(roomId, late, 3L, listOf(laterCopy))
        // A second message from the earliest sender must not become a second candidate row.
        val earliestAgain = text(roomId, early, 4L, listOf(laterCopy.copy(fileName = "again.bin")))
        // Inserted so neither insertion order nor attachment-row order starts with the earliest message.
        messages.store(earliestAgain)
        messages.store(latest)
        messages.store(middle)
        messages.store(earliest)

        assertEquals(
            listOf(early, mid, late),
            messages.findFileSenders(shared.fileId),
            "one row per sender; chronological by each sender's earliest message, not by sender id",
        )
        assertEquals(
            listOf(earliest.messageId, middle.messageId, latest.messageId, earliestAgain.messageId).toSet(),
            messages.findMessageIdsByFileId(shared.fileId).toSet(),
        )
        assertEquals(
            shared,
            messages.findFileAttachment(shared.fileId),
            "the earliest message's metadata wins (shared.bin), not the later distinguishable rows",
        )
    }

    @Test
    fun findFileSenders_sameSecond_tiesByMessageId() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val roomId = RoomId(Uuid.random())
        seedRoom(db, roomId, name = "tie")
        val smaller = MessageId(Uuid.random())
        val larger = MessageId(Uuid.random())
        val (firstId, secondId) = listOf(smaller, larger).sorted()
        val firstSender = AccountId("z-tie")
        val secondSender = AccountId("a-tie")
        val shared = attachment('f', "tie.bin", null, 5L)
        // Same second: only message_id can break the tie, and z-tie owns the smaller id.
        val first = text(roomId, firstSender, 5L, listOf(shared), messageId = firstId)
        val second = text(roomId, secondSender, 5L, listOf(shared), messageId = secondId)
        messages.store(second)
        messages.store(first)

        assertEquals(
            listOf(firstSender, secondSender),
            messages.findFileSenders(shared.fileId),
            "same-second senders tie-break on the smallest message id, not sender id or insertion order",
        )
        assertEquals(shared, messages.findFileAttachment(shared.fileId))
    }

    @Test
    fun findFileAttachment_readsColumnsWithoutDecodingPayload() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val roomId = RoomId(Uuid.random())
        seedRoom(db, roomId, name = "no-payload")
        val only = attachment('e', "kept.bin", "application/x-kept", 77L)
        val msg = text(roomId, FixtureAccountId, 1L, listOf(only))
        messages.store(msg)

        // Corrupt the payload blob: a payload-parsing lookup must now fail, the mirror must not.
        connection!!.driver.execute(
            identifier = null,
            sql = "UPDATE messages SET message_payload = X'00' WHERE message_id = ?",
            parameters = 1,
            binders = { bindString(0, msg.messageId.value.toHexString()) },
        )
        assertFails { messages.findById(msg.messageId) }

        assertEquals(only, messages.findFileAttachment(only.fileId))
        assertEquals(listOf(FixtureAccountId), messages.findFileSenders(only.fileId))
        assertEquals(listOf(msg.messageId), messages.findMessageIdsByFileId(only.fileId))
    }
}
