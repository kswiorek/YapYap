package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDerivedRooms
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * SQL contract for the attachment metadata mirror (design §12/§19, orchestrator cleanup Point 12):
 * the DAG insert copies `file_name`/`mime_type`/`total_bytes` into `message_attachments`, and the
 * request path reads senders and size from those columns instead of decoding the message payload.
 * The last tests write the rows through the DAG engine's append and ingest.
 */
class MessageAttachmentsMetadataTest {

    private val world = ChatWorld()
    private val messages = world.messages
    private val room = world.room

    @AfterTest
    fun closeDb() = world.close()

    private fun fileId(c: Char) = FileId(c.toString().repeat(64))

    private fun attachment(c: Char, name: String, mimeType: String?, totalBytes: Long) =
        MessageAttachment(fileId = fileId(c), fileName = name, mimeType = mimeType, totalBytes = totalBytes)

    private fun text(
        sender: AccountId,
        tick: Long,
        attachments: List<MessageAttachment>,
        messageId: MessageId = MessageId(Uuid.random()),
    ) = world.text(sender, at = tick, attachments = attachments, id = messageId)

    @Test
    fun insertMessage_writesAttachmentMetadataColumns() = runTest {
        val withMime = attachment('a', "photo.jpg", "image/jpeg", 1_024L)
        val withoutMime = attachment('b', "blob.bin", null, 4_096L)
        val msg = text(FixtureAccountId, 1L, listOf(withMime, withoutMime))

        world.store(msg)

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
        val earliest = text(early, 1L, listOf(shared))
        val middle = text(mid, 2L, listOf(midCopy))
        val latest = text(late, 3L, listOf(laterCopy))
        // A second message from the earliest sender must not become a second candidate row.
        val earliestAgain = text(early, 4L, listOf(laterCopy.copy(fileName = "again.bin")))
        // Inserted so neither insertion order nor attachment-row order starts with the earliest message.
        world.store(earliestAgain)
        world.store(latest)
        world.store(middle)
        world.store(earliest)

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
        val smaller = MessageId(Uuid.random())
        val larger = MessageId(Uuid.random())
        val (firstId, secondId) = listOf(smaller, larger).sorted()
        val firstSender = AccountId("z-tie")
        val secondSender = AccountId("a-tie")
        val shared = attachment('f', "tie.bin", null, 5L)
        // Same second: only message_id can break the tie, and z-tie owns the smaller id.
        val first = text(firstSender, 5L, listOf(shared), messageId = firstId)
        val second = text(secondSender, 5L, listOf(shared), messageId = secondId)
        world.store(second)
        world.store(first)

        assertEquals(
            listOf(firstSender, secondSender),
            messages.findFileSenders(shared.fileId),
            "same-second senders tie-break on the smallest message id, not sender id or insertion order",
        )
        assertEquals(shared, messages.findFileAttachment(shared.fileId))
    }

    @Test
    fun findFileAttachment_readsColumnsWithoutDecodingPayload() = runTest {
        val only = attachment('e', "kept.bin", "application/x-kept", 77L)
        val msg = text(FixtureAccountId, 1L, listOf(only))
        world.store(msg)

        // Corrupt the payload blob: a payload-parsing lookup must now fail, the mirror must not.
        world.execute("UPDATE messages SET message_payload = X'00' WHERE message_id = '${msg.messageId.value.toHexString()}'")
        assertFails { messages.findById(msg.messageId) }

        assertEquals(only, messages.findFileAttachment(only.fileId))
        assertEquals(listOf(FixtureAccountId), messages.findFileSenders(only.fileId))
        assertEquals(listOf(msg.messageId), messages.findMessageIdsByFileId(only.fileId))
    }

    @Test
    fun findFileSenders_tieBreak_takesEachSendersEarliestSecondAndSmallestIdApart() = runTest {
        val (smallest, middle, largest) = List(3) { MessageId(Uuid.random()) }.sorted()
        val shared = attachment('9', "shared.bin", null, 5L)
        // `z-early`'s smallest id belongs to its later message while its earliest one carries the largest:
        // MIN(created_at) and MIN(message_id) are independent group aggregates, so `z-early` still comes first.
        world.store(
            text(AccountId("z-early"), 2L, listOf(shared.copy(fileName = "later.bin")), messageId = smallest),
            text(AccountId("m-mid"), 1L, listOf(shared), messageId = middle),
            text(AccountId("z-early"), 1L, listOf(shared.copy(fileName = "early.bin")), messageId = largest),
        )

        assertEquals(listOf(AccountId("z-early"), AccountId("m-mid")), messages.findFileSenders(shared.fileId))
        // The metadata row follows the message order, not the sender order: `m-mid`'s id is the smaller
        // of the two earliest-second messages.
        assertEquals(shared, messages.findFileAttachment(shared.fileId))
    }

    private fun engine() = DefaultDagEngine(
        messageRepository = messages,
        causalHoldRepository = world.causalHolds,
        roomRepository = world.rooms,
        derivedRooms = NoDerivedRooms,
        identityReader = FakeLocalConfirmation(),
        localIdentity = FakeIdentities(localAccountId = world.me, localDeviceId = FixtureDevicePeerId),
        signatureProvider = FakeSignatureProvider(),
        cryptoProvider = DefaultCryptoProvider(),
        clock = FakeClock(epochSeconds(1_000_000L)),
    )

    @Test
    fun append_writesOneRowPerAttachment() = runTest {
        val attachments = listOf(attachment('1', "a.bin", null, 10L), attachment('2', "b.bin", null, 11L))

        val payload = engine().append(room, MessageDraft.Text("hi", attachments))

        for (attachment in attachments) {
            assertEquals(listOf(payload.messageId), messages.findMessageIdsByFileId(attachment.fileId))
            assertEquals(attachment, messages.findFileAttachment(attachment.fileId))
            assertEquals(listOf(world.me), messages.findFileSenders(attachment.fileId))
        }
    }

    @Test
    fun ingest_orphan_writesItsAttachmentRows() = runTest {
        val only = attachment('3', "orphan.bin", null, 12L)
        val orphan = world.text(parents = listOf(MessageId(Uuid.random())), attachments = listOf(only))

        assertIs<IngestResult.BecameOrphan>(engine().ingest(orphan))

        assertEquals(listOf(orphan.messageId), messages.findMessageIdsByFileId(only.fileId))
        assertEquals(only, messages.findFileAttachment(only.fileId))
    }

    @Test
    fun ingest_duplicate_keepsOneRowPerAttachment() = runTest {
        val only = attachment('4', "once.bin", null, 13L)
        val engine = engine()
        val payload = engine.append(room, MessageDraft.Text("hi", listOf(only)))

        engine.ingest(payload)
        engine.ingest(payload)

        assertEquals(listOf(payload.messageId), messages.findMessageIdsByFileId(only.fileId))
        assertEquals(only, messages.findFileAttachment(only.fileId))
    }
}
