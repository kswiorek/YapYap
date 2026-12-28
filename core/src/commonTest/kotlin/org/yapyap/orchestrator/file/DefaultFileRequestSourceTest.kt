package org.yapyap.orchestrator.file

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The routing-facing questions about a file: held coverage, candidate accounts, total bytes and the serve gate. */
class DefaultFileRequestSourceTest {
    private val world = FileWorld()
    private val chat = world.chat

    @AfterTest
    fun closeWorld() = world.close()

    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val senderAccount = AccountId("coordinator-sender")
    private val ownAccount = chat.me
    private val strangerAccount = AccountId("coordinator-stranger")
    private val mediaOwner = AccountId("media-owner")
    private val smallImage = FileId("1".repeat(64))

    private suspend fun TestScope.source(messages: MessageRepository = world.stores.messages) =
        world.requestSource(world.startEngine(this), messages)

    private fun attachment(id: FileId = fileId, totalBytes: Long = 1_000L) =
        MessageAttachment(id, "img.jpg", "image/jpeg", totalBytes)

    private suspend fun message(
        sender: AccountId = senderAccount,
        attachment: MessageAttachment = attachment(),
        parents: List<MessageId> = emptyList(),
        at: Long = 10_000L,
    ) = chat.store(chat.text(sender, parents, at = at, attachments = listOf(attachment)))

    private suspend fun hold(id: FileId = fileId, totalBytes: Long = 1_000L) =
        world.stores.fileDescriptors.upsert(world.descriptor(world.unhashedManifest(id, totalBytes)))

    private suspend fun hotMedia(fileId: FileId, totalBytes: Long = 100L) {
        val subject = MetadataSubject.Account(mediaOwner)
        world.stores.metadata.replace(
            subject, RoomId.GLOBAL, emptyList(),
            listOf(StoredMediaRef(subject, RoomId.GLOBAL, "avatar", MediaRef(fileId, "image/png", totalBytes, null))),
        )
    }

    private suspend fun joinGlobal(vararg accounts: AccountId) {
        chat.addRoom(id = RoomId.GLOBAL)
        accounts.forEach { chat.join(it, RoomId.GLOBAL) }
    }

    @Test
    fun requestTotalBytes_prefersAttachmentFallsBackToRow() = runTest {
        val source = source()
        val receives = world.stores.fileReceives
        assertNull(source.requestTotalBytes(fileId))
        message(attachment = attachment(totalBytes = 100L * 1024 * 1024))
        assertEquals(100L * 1024 * 1024, source.requestTotalBytes(fileId))

        // The attachment's mirrored row wins over any receive row for the same file.
        receives.upsert(world.receiveRow(world.unhashedManifest(fileId, 7L), FileReceiveStatus.IN_FLIGHT))
        assertEquals(100L * 1024 * 1024, source.requestTotalBytes(fileId))

        // No message references the second file: the receive row is the only source.
        val receiveOnly = FileId("b".repeat(64))
        receives.upsert(world.receiveRow(world.unhashedManifest(receiveOnly, 42L), FileReceiveStatus.IN_FLIGHT))
        assertEquals(42L, source.requestTotalBytes(receiveOnly))
        assertNull(
            source.requestTotalBytes(FileId("c".repeat(64))),
            "neither an attachment nor a receive row: unknown size",
        )
    }

    @Test
    fun serveGate_allowsActiveRefusesStranger() = runTest {
        val source = source()
        hold()
        message()
        chat.join(senderAccount)

        assertTrue(source.canServe(fileId, senderAccount))
        assertFalse(source.canServe(fileId, strangerAccount), "never-member is refused")
    }

    @Test
    fun serveGate_removedMemberSeesOnlyEra() = runTest {
        val source = source()
        val eraFile = FileId("a".repeat(64))
        val removalFile = FileId("b".repeat(64))
        val afterFile = FileId("c".repeat(64))
        listOf(eraFile, removalFile, afterFile).forEach { hold(it) }
        val era = message(attachment = attachment(eraFile))
        val removal = message(attachment = attachment(removalFile), parents = listOf(era.messageId))
        message(attachment = attachment(afterFile), parents = listOf(removal.messageId))
        chat.remove(senderAccount, at = removal.messageId, status = RoomMemberStatus.REMOVED)

        assertTrue(source.canServe(eraFile, senderAccount), "an ancestor of the removal node")
        assertTrue(source.canServe(removalFile, senderAccount), "the removal node itself")
        assertFalse(source.canServe(afterFile, senderAccount), "after the removal")
    }

    @Test
    fun serveGate_allowsLargeFetch_refusesMissing() = runTest {
        val source = source()
        hold(totalBytes = 100L * 1024 * 1024)
        message()
        chat.join(senderAccount)
        // Fetch serves any size through the same per-account gate.
        assertTrue(source.canServe(fileId, senderAccount))

        assertFalse(source.canServe(FileId("a".repeat(64)), senderAccount))
    }

    @Test
    fun requestCandidates_sendersFirstOwnLast() = runTest {
        val source = source()
        val other = AccountId("coordinator-other")
        // Stored out of order: candidate order follows each sender's earliest message, and a second message of one
        // sender adds no second candidate.
        message(senderAccount, at = 9_002L)
        message(other, at = 9_001L)
        message(ownAccount, at = 8_999L)
        message(senderAccount, at = 9_000L)

        assertEquals(listOf(senderAccount, other, ownAccount), source.requestCandidates(fileId))
    }

    @Test
    fun requestCandidates_withoutPayloads_stillAnswersFromColumns() = runTest {
        // Point 12: the seeker needs senders and size, never the message payload.
        val columnsOnly = object : MessageRepository by world.stores.messages {
            override suspend fun findById(messageId: MessageId): StoredMessage =
                error("findById decodes the payload; the request path must not call it")
        }
        val source = source(messages = columnsOnly)
        val other = AccountId("coordinator-other")
        message(senderAccount, at = 9_000L)
        message(other, at = 9_001L)

        assertEquals(listOf(senderAccount, other, ownAccount), source.requestCandidates(fileId))
        assertEquals(1_000L, source.requestTotalBytes(fileId))
    }

    @Test
    fun heldCoverage_reportsContiguousAndMissing() = runTest {
        val source = source()
        val receives = world.stores.fileReceives
        receives.upsert(
            world.receiveRow(world.unhashedManifest(fileId), FileReceiveStatus.IN_FLIGHT, contiguousBytes = 100L),
        )
        receives.stageChunks(
            fileId,
            listOf(StagedRange(100L, 50L, ByteArray(50)), StagedRange(200L, 50L, ByteArray(50))),
            FileReceiveStatus.IN_FLIGHT,
            world.clock.now(),
        )
        val coverage = assertNotNull(source.heldCoverage(fileId))
        assertEquals(100L, coverage.contiguousBytes)
        val missing = coverage.missingRanges.single()
        assertEquals(150L, missing.startBytes)
        assertEquals(50L, missing.lengthBytes)
    }

    @Test
    fun canServe_mediaLeg_servesActiveScopeMemberOnly() = runTest {
        val source = source()
        val member = AccountId("scope-member")
        val removed = AccountId("scope-removed")
        joinGlobal(member)
        chat.join(removed, RoomId.GLOBAL, mask = 0, status = RoomMemberStatus.REMOVED)
        hotMedia(smallImage)
        hold(smallImage, 100L)

        assertTrue(source.canServe(smallImage, member))
        assertFalse(source.canServe(smallImage, removed))
        assertFalse(source.canServe(smallImage, strangerAccount))
    }

    @Test
    fun requestCandidates_mediaRef_subjectFirstThenScopeMembersOwnLast() = runTest {
        val source = source()
        val member = AccountId("scope-member")
        joinGlobal(member, ownAccount, mediaOwner)
        hotMedia(smallImage)

        assertEquals(listOf(mediaOwner, member, ownAccount), source.requestCandidates(smallImage))
    }

    @Test
    fun requestCandidates_mediaRefAndMessageSender_subjectFirstThenSendersThenScopeMembers() = runTest {
        val source = source()
        val member = AccountId("scope-member")
        joinGlobal(member, senderAccount)
        hotMedia(fileId)
        message()

        assertEquals(listOf(mediaOwner, senderAccount, member, ownAccount), source.requestCandidates(fileId))
    }

    @Test
    fun requestTotalBytes_mediaRefOnly_fallsBackToTheRef() = runTest {
        val source = source()
        hotMedia(smallImage, totalBytes = 321L)

        assertEquals(321L, source.requestTotalBytes(smallImage))
    }
}
