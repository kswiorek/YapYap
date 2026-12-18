package org.yapyap.orchestrator.file

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** The routing-facing questions about a file: held coverage, candidate accounts, total bytes and the serve gate. */
@OptIn(ExperimentalCoroutinesApi::class)
class DefaultFileRequestSourceTest {
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()


    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val senderAccount = AccountId("coordinator-sender")
    private val ownAccount = AccountId("coordinator-own")
    private val strangerAccount = AccountId("coordinator-stranger")
    private val roomId = RoomId(Uuid.random())
    private val senderDevice = PeerId("coordinator-sender-device")
    private val now = epochSeconds(10_000L)
    private val mediaOwner = AccountId("media-owner")
    private val smallImage = FileId("1".repeat(64))

    private class Harness(
        val receives: FileReceiveStore,
        val descriptors: FileDescriptorStore,
        val messages: FakeMessageRepository,
        val rooms: FakeRoomRepository,
        val source: DefaultFileRequestSource,
    )

    private suspend fun harness(
        memberships: Map<Pair<RoomId, AccountId>, FakeRoomRepository.Member> = emptyMap(),
        media: MetadataReader = FakeMetadataRepository(),
    ): Harness {
        val db = openMemoryDatabase().database
        val clock = FakeClock(now)
        val io = UnconfinedTestDispatcher()
        val receives = DefaultFileReceiveStore(db, io)
        val descriptors = DefaultFileDescriptorStore(db, io)
        val messages = FakeMessageRepository()
        val rooms = FakeRoomRepository(memberships)
        val files = NioFileAccess()
        val work = tempDirs.create("yapyap-sourcetest")
        val crypto = DefaultCryptoProvider()
        val config = MutableStateFlow(OrchestratorConfig())
        val store = DefaultFileStore(descriptors, crypto, files, Path(work.toString(), "store"), clock)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
            pullRows = DefaultPendingFilePullStore(db, io),
            crypto = crypto,
            files = files,
            paths = ReceivePaths(Path(work.toString(), "incoming")),
            config = config,
            fileStore = store,
            clock = clock,
        )
        val source = DefaultFileRequestSource(
            messages = messages,
            visibility = DefaultRoomVisibility(messages, rooms),
            receives = receives,
            descriptors = descriptors,
            localIdentity = FakeLocalIdentity(ownAccount),
            coverage = engine,
            media = media,
            rooms = rooms,
        )
        return Harness(receives, descriptors, messages, rooms, source)
    }

    private fun textMessage(
        messageId: MessageId,
        sender: AccountId,
        attachments: List<MessageAttachment> = listOf(
            MessageAttachment(
                fileId,
                "img.jpg",
                "image/jpeg",
                1_000L
            )
        ),
        createdAt: Instant = now,
    ) = DagPayload.Text(
        messageId = messageId,
        roomId = roomId,
        senderAccountId = sender,
        authorDeviceId = senderDevice,
        prevIds = emptyList(),
        createdAt = createdAt,
        text = "look",
        attachments = attachments,
    )

    private fun hotMedia(fileId: FileId, totalBytes: Long = 100L) = StoredMediaRef(
        subject = MetadataSubject.Account(mediaOwner),
        scopeRoom = RoomId.GLOBAL,
        key = "avatar",
        ref = MediaRef(fileId, "image/png", totalBytes, null),
    )

    private suspend fun upsertHeld(h: Harness, totalBytes: Long, fileId: FileId = this.fileId) {
        h.descriptors.upsert(
            FileDescriptor(
                manifest = FileManifest(fileId, totalBytes, 1024 * 1024, emptyList(), "img.jpg", "image/jpeg"),
                storage = FileStorage.COPY,
                source = FileSource.LocalPath(Path("/tmp/img.jpg")),
                status = FileDescriptorStatus.HELD,
                createdAt = now,
            )
        )
    }

    @Test
    fun requestTotalBytes_prefersAttachmentFallsBackToRow() = runTest {
        val h = harness()
        assertNull(h.source.requestTotalBytes(fileId))
        val mid = MessageId(Uuid.random())
        val big = MessageAttachment(fileId, "big.bin", null, 100L * 1024 * 1024)
        val payload = textMessage(mid, senderAccount).copy(attachments = listOf(big))
        h.messages.seed(payload)
        h.messages.attachments[fileId] = listOf(mid)
        assertEquals(100L * 1024 * 1024, h.source.requestTotalBytes(fileId))

        // The attachment's mirrored row wins over any receive row for the same file.
        h.receives.upsert(
            FileReceiveRow(
                manifest = FileManifest(fileId, 7L, 1024 * 1024, emptyList(), "img.jpg", null),
                status = FileReceiveStatus.IN_FLIGHT,
                contiguousBytes = 0L,
                hashMismatches = 0,
                createdAt = now,
                updatedAt = now,
            )
        )
        assertEquals(100L * 1024 * 1024, h.source.requestTotalBytes(fileId))

        // No message references the second file: the receive row is the only source.
        val receiveOnly = FileId("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        h.receives.upsert(
            FileReceiveRow(
                manifest = FileManifest(receiveOnly, 42L, 1024 * 1024, emptyList(), "only.bin", null),
                status = FileReceiveStatus.IN_FLIGHT,
                contiguousBytes = 0L,
                hashMismatches = 0,
                createdAt = now,
                updatedAt = now,
            )
        )
        assertEquals(42L, h.source.requestTotalBytes(receiveOnly))
        assertNull(
            h.source.requestTotalBytes(FileId("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")),
            "neither an attachment nor a receive row: unknown size",
        )
    }

    @Test
    fun serveGate_allowsActiveRefusesStranger() = runTest {
        val h = harness()
        upsertHeld(h, totalBytes = 1_000L)
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.rooms.members[roomId to senderAccount] = FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null)

        assertTrue(h.source.canServe(fileId, senderAccount))
        assertFalse(h.source.canServe(fileId, strangerAccount), "never-member is refused")
    }

    @Test
    fun serveGate_removedMemberSeesOnlyEra() = runTest {
        val h = harness()
        upsertHeld(h, totalBytes = 1_000L)
        val removal = MessageId(Uuid.random())
        val eraMessage = MessageId(Uuid.random())
        val afterMessage = MessageId(Uuid.random())
        h.messages.seed(textMessage(eraMessage, senderAccount))
        h.messages.seed(textMessage(afterMessage, senderAccount))
        h.messages.attachments[fileId] = listOf(eraMessage, afterMessage)
        h.messages.parents[removal] = listOf(eraMessage)
        h.rooms.members[roomId to senderAccount] =
            FakeRoomRepository.Member(RoomMemberStatus.REMOVED, removal)

        // Era file (ancestor of the removal node): visible.
        h.messages.attachments[fileId] = listOf(eraMessage)
        assertTrue(h.source.canServe(fileId, senderAccount))
        // Post-removal file: not visible.
        h.messages.attachments[fileId] = listOf(afterMessage)
        assertFalse(h.source.canServe(fileId, senderAccount))
        // The removal node itself names a message: visible.
        h.messages.seed(textMessage(removal, senderAccount))
        h.messages.attachments[fileId] = listOf(removal)
        assertTrue(h.source.canServe(fileId, senderAccount))
    }

    @Test
    fun serveGate_allowsLargeFetch_refusesMissing() = runTest {
        val h = harness()
        upsertHeld(h, totalBytes = 100L * 1024 * 1024)
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.rooms.members[roomId to senderAccount] = FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null)
        // Fetch serves any size through the same per-account gate.
        assertTrue(h.source.canServe(fileId, senderAccount))

        assertFalse(
            h.source.canServe(
                FileId("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
                senderAccount
            )
        )
    }

    @Test
    fun requestCandidates_sendersFirstOwnLast() = runTest {
        val h = harness()
        val other = AccountId("coordinator-other")
        val ownFirst = MessageId(Uuid.random())
        val m1 = MessageId(Uuid.random())
        val m2 = MessageId(Uuid.random())
        // A second message from m1's sender must not yield a second candidate row.
        val m1Again = MessageId(Uuid.random())
        h.messages.seed(textMessage(ownFirst, ownAccount, createdAt = epochSeconds(8_999L)))
        h.messages.seed(textMessage(m1, senderAccount, createdAt = epochSeconds(9_000L)))
        h.messages.seed(textMessage(m2, other, createdAt = epochSeconds(9_001L)))
        h.messages.seed(textMessage(m1Again, senderAccount, createdAt = epochSeconds(9_002L)))
        // Deliberately not in chronological order: candidate order must follow the earliest message.
        h.messages.attachments[fileId] = listOf(m1Again, m2, ownFirst, m1)
        assertEquals(
            listOf(senderAccount, other, ownAccount),
            h.source.requestCandidates(fileId),
            "senders ordered by their earliest message, deduped, own account last",
        )
    }

    @Test
    fun requestCandidates_withoutPayloads_stillAnswersFromColumns() = runTest {
        val h = harness()
        val other = AccountId("coordinator-other")
        val m1 = MessageId(Uuid.random())
        val m2 = MessageId(Uuid.random())
        h.messages.seed(textMessage(m1, senderAccount, createdAt = epochSeconds(9_000L)))
        h.messages.seed(textMessage(m2, other, createdAt = epochSeconds(9_001L)))
        h.messages.attachments[fileId] = listOf(m1, m2)
        // Point 12: the seeker needs senders and size, never the message payload.
        h.messages.payloadReadable = false

        assertEquals(listOf(senderAccount, other, ownAccount), h.source.requestCandidates(fileId))
        assertEquals(1_000L, h.source.requestTotalBytes(fileId))
    }

    @Test
    fun heldCoverage_reportsContiguousAndMissing() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                manifest = FileManifest(fileId, 1_000L, 1024 * 1024, emptyList(), "img.jpg", null),
                status = FileReceiveStatus.IN_FLIGHT,
                contiguousBytes = 100L,
                hashMismatches = 0,
                createdAt = now,
                updatedAt = now,
            )
        )
        h.receives.stageChunks(
            fileId,
            listOf(StagedRange(100L, 50L, ByteArray(50)), StagedRange(200L, 50L, ByteArray(50))),
            FileReceiveStatus.IN_FLIGHT,
            now,
        )
        val coverage = assertNotNull(h.source.heldCoverage(fileId))
        assertEquals(100L, coverage.contiguousBytes)
        assertEquals(1, coverage.missingRanges.size)
        assertEquals(150L, coverage.missingRanges.single().startBytes)
        assertEquals(50L, coverage.missingRanges.single().lengthBytes)
    }

    @Test
    fun canServe_mediaLeg_servesActiveScopeMemberOnly() = runTest {
        val media = FakeMetadataRepository()
        val member = AccountId("scope-member")
        val removed = AccountId("scope-removed")
        val h = harness(
            media = media,
            memberships = mapOf(
                (RoomId.GLOBAL to member) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
                (RoomId.GLOBAL to removed) to FakeRoomRepository.Member(RoomMemberStatus.REMOVED, null),
            ),
        )
        media.replace(MetadataSubject.Account(mediaOwner), RoomId.GLOBAL, emptyList(), listOf(hotMedia(smallImage)))
        upsertHeld(h, 100L, smallImage)

        assertTrue(h.source.canServe(smallImage, member))
        assertFalse(h.source.canServe(smallImage, removed))
        assertFalse(h.source.canServe(smallImage, strangerAccount))
    }

    @Test
    fun requestCandidates_mediaRef_subjectFirstThenScopeMembersOwnLast() = runTest {
        val media = FakeMetadataRepository()
        val member = AccountId("scope-member")
        val h = harness(
            media = media,
            memberships = mapOf(
                (RoomId.GLOBAL to member) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
                (RoomId.GLOBAL to ownAccount) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
                (RoomId.GLOBAL to mediaOwner) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
            ),
        )
        media.replace(MetadataSubject.Account(mediaOwner), RoomId.GLOBAL, emptyList(), listOf(hotMedia(smallImage)))

        assertEquals(listOf(mediaOwner, member, ownAccount), h.source.requestCandidates(smallImage))
    }

    @Test
    fun requestCandidates_mediaRefAndMessageSender_subjectFirstThenSendersThenScopeMembers() = runTest {
        val media = FakeMetadataRepository()
        val member = AccountId("scope-member")
        val h = harness(
            media = media,
            memberships = mapOf(
                (RoomId.GLOBAL to member) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
                (RoomId.GLOBAL to senderAccount) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
            ),
        )
        media.replace(MetadataSubject.Account(mediaOwner), RoomId.GLOBAL, emptyList(), listOf(hotMedia(fileId)))
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)

        assertEquals(listOf(mediaOwner, senderAccount, member, ownAccount), h.source.requestCandidates(fileId))
    }

    @Test
    fun requestTotalBytes_mediaRefOnly_fallsBackToTheRef() = runTest {
        val media = FakeMetadataRepository()
        val h = harness(media = media)
        media.replace(
            MetadataSubject.Account(mediaOwner), RoomId.GLOBAL, emptyList(),
            listOf(hotMedia(smallImage, totalBytes = 321L)),
        )

        assertEquals(321L, h.source.requestTotalBytes(smallImage))
    }
}
