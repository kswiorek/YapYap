package org.yapyap.orchestrator.dag

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakeLocalConfirmation
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSignatureProvider
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class MessageAttachmentsIndexTest {
    private val testAccount = AccountId("test-account")
    private val testDeviceId = PeerId("test-devicetest-devicetest-devicetest-devicetest-device00")
    private val roomId = RoomId(Uuid.random())

    private fun engine(
        messageRepo: FakeMessageRepository,
    ): DefaultDagEngine {
        val roomRepo = FakeRoomRepository()
        // Wire renderable-query visibility (FakeMessageRepository delegates to room repo).
        messageRepo.roomRepository = roomRepo
        return DefaultDagEngine(
            messageRepository = messageRepo,
            causalHoldRepository = FakeCausalHoldRepository(messageRepo),
            roomRepository = roomRepo,
            directRooms = NoDirectRooms,
            identityReader = FakeLocalConfirmation(),
            localIdentity = FakeIdentityResolver(testAccount, testDeviceId),
            signatureProvider = FakeSignatureProvider(),
            cryptoProvider = DefaultCryptoProvider(),
            clock = object : kotlin.time.Clock {
                override fun now(): Instant = epochSeconds(1_000_000L)
            },
        )
    }

    private fun attachment(i: Int) = MessageAttachment(
        fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b8" + "0123456789abcdef"[i % 16] + "0123456789abcdef"[(i / 16) % 16]),
        fileName = "file-$i.bin",
        mimeType = null,
        totalBytes = 10L + i,
    )

    @Test
    fun append_writesOneIndexRowPerAttachment() = runTest {
        val repo = FakeMessageRepository()
        val dag = engine(repo)
        val payload = dag.append(roomId, MessageDraft.Text("hi", listOf(attachment(0), attachment(1))))
        val text = payload as DagPayload.Text
        assertEquals(2, text.attachments.size)
        for (attachment in text.attachments) {
            assertEquals(listOf(payload.messageId), repo.findMessageIdsByFileId(attachment.fileId))
            // Point 12: the mirrored metadata columns carry the payload attachment.
            assertEquals(attachment, repo.findFileAttachment(attachment.fileId))
            assertEquals(listOf(testAccount), repo.findFileSenders(attachment.fileId))
        }
    }

    @Test
    fun orphanArrival_writesIndexRows() = runTest {
        val repo = FakeMessageRepository()
        val dag = engine(repo)
        val orphan = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = testAccount,
            authorDeviceId = testDeviceId,
            prevIds = listOf(MessageId(Uuid.random())),
            createdAt = epochSeconds(1_000_000L),
            text = "orphan",
            attachments = listOf(attachment(0)),
            authorSignature = byteArrayOf(0x01),
        )
        val result = dag.ingest(orphan)
        assertTrue(result is IngestResult.BecameOrphan)
        assertEquals(listOf(orphan.messageId), repo.findMessageIdsByFileId(orphan.attachments[0].fileId))
        assertEquals(orphan.attachments[0], repo.findFileAttachment(orphan.attachments[0].fileId))
    }

    @Test
    fun duplicateIngest_keepsOneRowPerPair() = runTest {
        val repo = FakeMessageRepository()
        val dag = engine(repo)
        val payload = dag.append(roomId, MessageDraft.Text("hi", listOf(attachment(0))))
        val text = payload as DagPayload.Text
        // Duplicate ingest of the same message: early dedup, no second index row.
        dag.ingest(text)
        dag.ingest(text)
        val fileId = text.attachments[0].fileId
        assertEquals(listOf(payload.messageId), repo.findMessageIdsByFileId(fileId))
        assertEquals(text.attachments[0], repo.findFileAttachment(fileId))
    }

    @Test
    fun fileSenders_dedupePerSender_earliestMessageOrder() = runTest {
        val repo = FakeMessageRepository()
        // Sender ids whose lexicographic order contradicts chronology: only the ordering passes.
        val early = AccountId("z-early")
        val late = AccountId("a-late")
        val shared = attachment(0)
        fun text(sender: AccountId, tick: Long, att: MessageAttachment) = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = sender,
            authorDeviceId = testDeviceId,
            prevIds = emptyList(),
            createdAt = epochSeconds(tick),
            text = "look",
            attachments = listOf(att),
        )
        // Inserted newest-first and with contradicting sender names: neither insertion order nor
        // sender id may drive the result. Every later row is distinguishable from the earliest one.
        repo.insert(
            text(late, 3_000L, shared.copy(fileName = "later.bin")),
            isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED,
        )
        repo.insert(
            text(early, 2_000L, shared.copy(fileName = "again.bin")),
            isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED,
        )
        repo.insert(
            text(early, 1_000L, shared),
            isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED,
        )

        assertEquals(listOf(early, late), repo.findFileSenders(shared.fileId))
        assertEquals(shared, repo.findFileAttachment(shared.fileId))
    }

    @Test
    fun fileSenders_tieBreakIsTheSendersSmallestId_perColumnMinLikeTheSql() = runTest {
        val repo = FakeMessageRepository()
        val shared = attachment(1)
        val ids = List(3) { MessageId(Uuid.random()) }.sorted()
        val smallest = ids[0]
        val middleId = ids[1]
        val largest = ids[2]
        // Same earliest second, so the id breaks the tie. `z-early`'s smallest id belongs to its
        // *later* message while its earliest message carries the largest: `MIN(created_at)` and
        // `MIN(message_id)` are independent group aggregates, so `z-early` still comes first.
        val zEarlyEarly = DagPayload.Text(
            messageId = largest, roomId = roomId, senderAccountId = AccountId("z-early"),
            authorDeviceId = testDeviceId, prevIds = emptyList(), createdAt = epochSeconds(1_000L),
            text = "look", attachments = listOf(shared.copy(fileName = "early.bin")),
        )
        val zEarlyLate = DagPayload.Text(
            messageId = smallest, roomId = roomId, senderAccountId = AccountId("z-early"),
            authorDeviceId = testDeviceId, prevIds = emptyList(), createdAt = epochSeconds(2_000L),
            text = "look", attachments = listOf(shared.copy(fileName = "later.bin")),
        )
        val mMid = DagPayload.Text(
            messageId = middleId, roomId = roomId, senderAccountId = AccountId("m-mid"),
            authorDeviceId = testDeviceId, prevIds = emptyList(), createdAt = epochSeconds(1_000L),
            text = "look", attachments = listOf(shared),
        )
        for (message in listOf(zEarlyLate, mMid, zEarlyEarly)) {
            repo.insert(
                message,
                isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED,
            )
        }

        assertEquals(
            listOf(AccountId("z-early"), AccountId("m-mid")),
            repo.findFileSenders(shared.fileId),
        )
        // The metadata row follows the message order, not the sender order: `m-mid`'s id is the
        // smaller of the two earliest-second messages.
        assertEquals(shared, repo.findFileAttachment(shared.fileId))
    }
}
