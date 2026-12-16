@file:OptIn(ExperimentalCoroutinesApi::class)
package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.file.io.JvmFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.MetadataSubjectKind
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.sync.DefaultRoomVisibility
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.NoopFileCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

/**
 * Orchestrator side: the pull trigger, the serve gate and candidate order,
 * re-requestable vs refused states, and accounting through [FileEvent]s.
 */
class FilePullCoordinatorTest {

    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val senderAccount = AccountId("coordinator-sender")
    private val ownAccount = AccountId("coordinator-own")
    private val strangerAccount = AccountId("coordinator-stranger")
    private val roomId = RoomId(Uuid.random())
    private val senderDevice = PeerId("coordinator-sender-device")
    private val now = epochSeconds(10_000L)

    private class Harness(
        val pending: PendingFilePullStore,
        val receives: FileReceiveStore,
        val descriptors: FileDescriptorStore,
        val messages: FakeMessageRepository,
        val rooms: FakeRoomRepository,
        val router: RecordingFileRouter,
        val pipeline: FakePipeline,
        val coordinator: DefaultFilePullCoordinator,
        val receiveEvents: MutableSharedFlow<FileReceiveEvent>,
        val source: DefaultFileRequestSource,
        val timeSource: TestTimeSource,
    )

    private suspend fun harness(
        timeSource: TestTimeSource = TestTimeSource(),
        memberships: Map<Pair<RoomId, AccountId>, FakeRoomRepository.Member> = emptyMap(),
        orchestratorConfig: OrchestratorConfig = OrchestratorConfig(),
        media: MetadataReader = FakeMetadataRepository(),
        mediaChanges: Flow<Unit> = emptyFlow(),
        mediaMaxBytes: Long = Long.MAX_VALUE,
    ): Harness {
        val db = openMemoryDatabase().database
        val clock = FakeClock(now)
        // Unconfined: SQLDelight's blocking driver work runs eagerly instead of racing
        // the test scheduler (the production default is a single-threaded IO dispatcher).
        val io = UnconfinedTestDispatcher()
        val receives = DefaultFileReceiveStore(db, io)
        val descriptors = DefaultFileDescriptorStore(db, io)
        val messages = FakeMessageRepository()
        val rooms = FakeRoomRepository(memberships)
        val router = RecordingFileRouter()
        val pipeline = FakePipeline()
        val files = JvmFileAccess()
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-coordtest-${MessageId(Uuid.random())}")
        files.createDirectories(work)
        val crypto = DefaultCryptoProvider()
        val config = MutableStateFlow(orchestratorConfig)
        val store = DefaultFileStore(descriptors, crypto, files, Path(work.toString(), "store"), clock)
        val pending = DefaultPendingFilePullStore(db, io)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
            pullRows = pending,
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
        val receiveEvents = MutableSharedFlow<FileReceiveEvent>(extraBufferCapacity = 16)
        // timeSource passed in
        val coordinator = DefaultFilePullCoordinator(
            pending = pending,
            receives = receives,
            descriptors = descriptors,
            control = engine,
            fileStore = store,
            fileCarrier = router.files,
            pipeline = pipeline,
            receiveEvents = receiveEvents,
            config = config,
            media = media,
            rooms = rooms,
            localIdentity = FakeLocalIdentity(ownAccount),
            mediaChanges = mediaChanges,
            mediaMaxBytes = MutableStateFlow(mediaMaxBytes),
            clock = clock,
            timeSource = timeSource,
        )
        return Harness(
            pending, receives, descriptors,
            messages, rooms, router, pipeline, coordinator, receiveEvents, source, timeSource,
        )
    }

    private fun textMessage(
        messageId: MessageId,
        sender: AccountId,
        room: RoomId = roomId,
        attachments: List<DagPayload.Attachment> = listOf(
            DagPayload.Attachment(fileId, "img.jpg", "image/jpeg", 1_000L)
        ),
        createdAt: Instant = now,
    ) = DagPayload.Text(
        messageId = messageId,
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = senderDevice,
        prevIds = emptyList(),
        createdAt = createdAt,
        text = "look",
        attachments = attachments,
    )

    @Test
    fun messageIngest_withAttachment_opensPendingAndStartsRequest() = runTest {
        val h = harness()
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.rooms.members[roomId to senderAccount] = FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null)

        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(mid, senderAccount)))
        advanceTimeBy(1.seconds)
        runCurrent()

        val pending = h.pending.find(fileId)
        assertNotNull(pending, "trigger opens a pending row")
        assertEquals(PendingFilePullStatus.PENDING, pending.status)
        assertEquals(1, h.router.startedFiles.size)
        assertEquals(fileId, h.router.startedFiles.single().first)
        assertEquals(false, h.router.startedFiles.single().second, "automatic trigger: routing waits the push window")
        h.coordinator.stop()
    }

    @Test
    fun readyFile_doesNotTrigger() = runTest {
        val h = harness()
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.READY, totalBytes = 1_000L,
                contiguousBytes = 1_000L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(mid, senderAccount)))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId))
        assertTrue(h.router.startedFiles.isEmpty())
        h.coordinator.stop()
    }

    @Test
    fun largeAttachment_belowAutoDownload_triggersRequest() = runTest {
        val h = harness()
        val mid = MessageId(Uuid.random())
        val big = DagPayload.Attachment(fileId, "big.bin", null, 100L * 1024 * 1024)
        val payload = textMessage(mid, senderAccount).copy(attachments = listOf(big))
        h.messages.seed(payload)
        h.messages.attachments[fileId] = listOf(mid)
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(payload))
        advanceTimeBy(1.seconds)
        runCurrent()
        // The orchestrator only decides to ask; routing pins the class and starts a large file
        // at once without waiting the small path's push window.
        assertNotNull(h.pending.find(fileId))
        assertEquals(1, h.router.startedFiles.size)
        assertEquals(fileId, h.router.startedFiles.single().first)
        assertEquals(false, h.router.startedFiles.single().second, "automatic trigger: routing decides by class")
        h.coordinator.stop()
    }

    @Test
    fun largeAttachment_aboveAutoDownload_leavesNoRowAndNoRequest() = runTest {
        val h = harness()
        val mid = MessageId(Uuid.random())
        val huge = DagPayload.Attachment(fileId, "huge.bin", "application/octet-stream", 300L * 1024 * 1024)
        val payload = textMessage(mid, senderAccount).copy(attachments = listOf(huge))
        h.messages.seed(payload)
        h.messages.attachments[fileId] = listOf(mid)
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(payload))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId), "no pull until the user downloads")
        assertTrue(h.router.startedFiles.isEmpty())
        // Above the limit nothing is stored: no DECLINED row is made up from the attachment.
        assertNull(h.receives.find(fileId))
        h.coordinator.stop()
    }

    @Test
    fun smallAttachment_aboveAutoDownload_waitsForUserAccept() = runTest {
        val h = harness(orchestratorConfig = OrchestratorConfig(autoDownloadMaxBytes = 0L))
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.coordinator.start(this)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(mid, senderAccount)))
        runCurrent()
        // The gate is about the user's attention, not the router's small/large boundary:
        // even a small file above it waits for the user's download.
        assertNull(h.pending.find(fileId), "no pull until the user downloads")
        assertTrue(h.router.startedFiles.isEmpty())
        assertNull(h.receives.find(fileId), "no row is written before an OFFER or a click")
        h.coordinator.stop()
    }

    @Test
    fun satisfiedAndReady_dropPending() = runTest {
        val h = harness()
        h.pending.upsertPending(fileId, now)
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.router.events.emit(FileEvent.RequestSatisfied(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId))

        h.pending.upsertPending(fileId, now)
        h.receiveEvents.emit(FileReceiveEvent.Ready(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId))
        h.coordinator.stop()
    }

    @Test
    fun unavailableMarked_declinedTerminalUntilRearmed() = runTest {
        val h = harness()
        h.pending.upsertPending(fileId, now)
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.router.events.emit(FileEvent.RequestUnavailable(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(PendingFilePullStatus.UNAVAILABLE, h.pending.find(fileId)?.status)

        // A new message referencing the file re-arms the trigger.
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.pipeline.emit(IngestResult.Inserted(textMessage(mid, senderAccount)))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(PendingFilePullStatus.PENDING, h.pending.find(fileId)?.status)
        assertTrue(h.router.startedFiles.isNotEmpty())
        h.coordinator.stop()
    }

    @Test
    fun noDirectConnection_keepsPending() = runTest {
        val h = harness()
        h.pending.upsertPending(fileId, now)
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.router.events.emit(FileEvent.NoDirectConnection(fileId))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNotNull(h.pending.find(fileId), "online-but-unconnectable stays pending for a later candidate")
        h.coordinator.stop()
    }

    @Test
    fun largeGapTrigger_abortsFetchAndStalls() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 100L * 1024 * 1024,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "big.bin", mimeType = null, hashMismatches = 0,
                createdAt = now, updatedAt = now - 601.seconds,
            )
        )
        h.coordinator.start(this)
        runCurrent()
        h.timeSource += Duration.parse("11m")
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, h.receives.find(fileId)?.status)
        assertEquals(listOf(fileId), h.router.abortedFiles)
        assertNotNull(h.pending.find(fileId), "stalled large receive re-opens the request")
        h.coordinator.stop()
    }

    @Test
    fun gapTrigger_stalledPrefixReopensRequestWithoutCancelling() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                // Silent for longer than fileStallTimeout (10 min): the gap trigger fires.
                createdAt = now - 11.minutes, updatedAt = now - 11.minutes,
            )
        )
        h.coordinator.start(this)
        runCurrent()
        h.timeSource += Duration.parse("11m")
        advanceTimeBy(61.seconds)
        runCurrent()
        val row = assertNotNull(h.pending.find(fileId), "stalled prefix re-opens the request")
        assertEquals(PendingFilePullStatus.PENDING, row.status)
        assertTrue(h.router.startedFiles.any { it.first == fileId })
        val receive = assertNotNull(h.receives.find(fileId))
        assertEquals(FileReceiveStatus.STALLED, receive.status)
        assertEquals(100L, receive.contiguousBytes, "P is kept: the gap trigger cancels nothing")
        h.coordinator.stop()
    }

    @Test
    fun gapTrigger_progressingPrefixDoesNotStall() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        h.coordinator.start(this)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(fileId)?.status)
        assertNull(h.pending.find(fileId), "a progressing receive is left alone")
        h.coordinator.stop()
    }

    @Test
    fun stalledReceive_reopensRequestOnSweep() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.STALLED, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 1,
                createdAt = now, updatedAt = now,
            )
        )
        h.coordinator.start(this)
        runCurrent()
        // The startup sweep runs before the periodic delay, so the stalled request re-opens at once.
        assertNotNull(h.pending.find(fileId), "the startup sweep re-opens the stalled request")
        assertTrue(h.router.startedFiles.isNotEmpty())
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNotNull(h.pending.find(fileId), "the periodic sweep keeps the request open")
        h.coordinator.stop()
    }

    @Test
    fun stalledPendingReceive_laterSweeps_reArmWithoutResettingTheSchedule() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.STALLED, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 1,
                createdAt = now, updatedAt = now,
            )
        )
        h.pending.upsertPending(fileId, now)
        h.coordinator.start(this)
        repeat(3) {
            advanceTimeBy(61.seconds)
            runCurrent()
        }
        assertTrue(h.router.startedFiles.isNotEmpty())
        assertTrue(
            h.router.startedFiles.none { (_, immediate) -> immediate },
            "an already-pending stalled file never moves routing's schedule to now",
        )
        h.coordinator.stop()
    }

    @Test
    fun stalledReceive_whoseRequestRanOutOfHolders_isNotReArmedBySweeps() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.STALLED, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 1,
                createdAt = now, updatedAt = now,
            )
        )
        // Every holder declined: UNAVAILABLE is terminal until a new message or the user re-opens.
        h.pending.upsertPending(fileId, now)
        h.pending.setUnavailable(fileId, now)
        h.coordinator.start(this)
        repeat(3) {
            advanceTimeBy(61.seconds)
            runCurrent()
        }
        assertEquals(PendingFilePullStatus.UNAVAILABLE, h.pending.find(fileId)?.status)
        assertTrue(h.router.startedFiles.isEmpty(), "no request re-armed every sweep")
        h.coordinator.stop()
    }

    @Test
    fun freshStall_reArmsARequestThatHadRunOutOfHolders() = runTest {
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        h.pending.upsertPending(fileId, now)
        h.pending.setUnavailable(fileId, now)
        h.coordinator.start(this)
        runCurrent()
        // The transfer that was delivering goes silent past the stall timeout.
        h.timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, h.receives.find(fileId)?.status)
        assertEquals(PendingFilePullStatus.PENDING, h.pending.find(fileId)?.status, "a fresh stall asks again")
        assertTrue(h.router.startedFiles.isNotEmpty())
        h.coordinator.stop()
    }

    @Test
    fun offerAcceptedAfterStart_thatNeverSendsAByte_stalls() = runTest {
        val h = harness()
        h.coordinator.start(this)
        runCurrent()
        // An OFFER accepted while running: IN_FLIGHT, and no chunk (so no Progress) ever arrives.
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 1_000L,
                contiguousBytes = 0L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(fileId)?.status, "its gap window starts now")
        h.timeSource += 11.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.STALLED, h.receives.find(fileId)?.status)
        assertNotNull(h.pending.find(fileId), "the stalled file is requested again")
        h.coordinator.stop()
    }

    @Test
    fun restartAfterLongSleep_doesNotFireGapTriggerAtOnce() = runTest {
        // A receive idle for longer than the stall timeout, then a restart: the fresh
        // marks on start mean the gap trigger waits a full timeout instead of firing at once.
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 1_000L,
                contiguousBytes = 100L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                // Last written long past the stall timeout: a check keyed on updatedAt would fire.
                createdAt = now - 11.minutes, updatedAt = now - 11.minutes,
            )
        )
        h.coordinator.start(this)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(fileId)?.status)
        assertNull(h.pending.find(fileId))
        // Even advancing the monotonic clock by only half the timeout still leaves it alone.
        h.timeSource += 5.minutes
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(fileId)?.status)
        h.coordinator.stop()
    }

    @Test
    fun slowPushPastGrace_getsNoRequest() = runTest {
        // A push progressing past the small-file grace period (60s) emits Progress, which
        // drops the pending row: no REQUEST goes out while bytes arrive.
        val h = harness()
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.IN_FLIGHT, totalBytes = 10_000L,
                contiguousBytes = 0L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        h.pending.upsertPending(fileId, now)
        h.coordinator.start(this)
        runCurrent()
        // Progress arrives before the grace period ends.
        h.receiveEvents.emit(FileReceiveEvent.Progress(fileId, 100L, 10_000L))
        advanceTimeBy(61.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId), "progressing push covers the grace period")
        assertTrue(h.router.startedFiles.isEmpty(), "no REQUEST while a push progresses")
        h.coordinator.stop()
    }

    @Test
    fun noSpace_isEndedAndNotReRequested() = runTest {
        val h = harness()
        val mid = MessageId(Uuid.random())
        h.messages.seed(textMessage(mid, senderAccount))
        h.messages.attachments[fileId] = listOf(mid)
        h.rooms.members[roomId to senderAccount] = FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null)
        // Simulate a NO_SPACE row (as the engine records on a full volume).
        h.receives.upsert(
            FileReceiveRow(
                fileId = fileId, status = FileReceiveStatus.NO_SPACE, totalBytes = 1_000L,
                contiguousBytes = 0L, manifest = ReceiveManifest(1024 * 1024, emptyList()),
                fileName = "img.jpg", mimeType = "image/jpeg", hashMismatches = 0,
                createdAt = now, updatedAt = now,
            )
        )
        h.coordinator.start(this)
        advanceTimeBy(1.seconds)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(mid, senderAccount)))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertNull(h.pending.find(fileId), "NO_SPACE is refused, never auto-resurrected")
        assertTrue(h.router.startedFiles.isEmpty())
        h.coordinator.stop()
    }

    // -- Helpers ---------------------------------------------------------------

    private val mediaOwner = AccountId("media-owner")

    private fun hotMedia(
        fileId: FileId,
        mimeType: String = "image/png",
        totalBytes: Long = 100L,
        key: String = "avatar",
        scope: RoomId = RoomId.GLOBAL,
    ) = StoredMediaRef(
        subject = MetadataSubject.Account(mediaOwner),
        scopeRoom = scope,
        key = key,
        ref = MediaRef(fileId, mimeType, totalBytes, null),
    )

    /** Returns [rows] verbatim from [hotMedia], so the coordinator's own filters are what the tests exercise. */
    private class FixedHotMedia(private val rows: List<StoredMediaRef>) : MetadataReader {
        override suspend fun entriesOf(subject: MetadataSubject, scopeRoom: RoomId) =
            emptyList<org.yapyap.protocol.envelopes.MetadataEntry>()

        override suspend fun entriesOfKind(kind: MetadataSubjectKind, scopeRoom: RoomId) =
            emptyMap<MetadataSubject, List<org.yapyap.protocol.envelopes.MetadataEntry>>()

        override suspend fun mediaOf(subject: MetadataSubject, scopeRoom: RoomId) =
            rows.filter { it.subject == subject && it.scopeRoom == scopeRoom }
        override suspend fun mediaByFile(fileId: FileId) = rows.filter { it.ref.fileId == fileId }
        override suspend fun hotMedia() = rows
    }

    private val smallImage = FileId("1".repeat(64))
    private val hugeImage = FileId("2".repeat(64))
    private val textFile = FileId("3".repeat(64))
    private val svgImage = FileId("4".repeat(64))

    @Test
    fun start_hotImageWithinLimit_pullsIt() = runTest {
        val h = harness(media = FixedHotMedia(listOf(hotMedia(smallImage))), mediaMaxBytes = 1_000L)

        h.coordinator.start(this)
        runCurrent()

        assertEquals(
            setOf(smallImage to false),
            h.router.startedFiles.toSet(),
            "the start sweep may re-arm the same row"
        )
        h.coordinator.stop()
    }

    @Test
    fun start_oversizeOrNonRasterHotRef_isNotPulled() = runTest {
        val rows = listOf(
            hotMedia(hugeImage, totalBytes = 5_000L),
            hotMedia(textFile, mimeType = "text/plain"),
            hotMedia(svgImage, mimeType = "image/svg+xml"),
        )
        val h = harness(media = FixedHotMedia(rows), mediaMaxBytes = 1_000L)

        h.coordinator.start(this)
        runCurrent()

        assertTrue(h.router.startedFiles.isEmpty())
        h.coordinator.stop()
    }

    @Test
    fun start_hotRefInScopeTheLocalAccountIsNotActiveIn_isNotPulled() = runTest {
        val foreign = RoomId(Uuid.random())
        val own = RoomId(Uuid.random())
        val left = RoomId(Uuid.random())
        val rows = listOf(
            hotMedia(hugeImage, scope = foreign),
            hotMedia(smallImage, scope = own),
            hotMedia(svgImage, scope = left),
        )
        val memberships = mapOf(
            (own to ownAccount) to FakeRoomRepository.Member(RoomMemberStatus.ACTIVE, null),
            (left to ownAccount) to FakeRoomRepository.Member(RoomMemberStatus.REMOVED, null),
        )
        val h = harness(memberships = memberships, media = FixedHotMedia(rows), mediaMaxBytes = 1_000L)

        h.coordinator.start(this)
        runCurrent()

        assertEquals(setOf(smallImage), h.router.startedFiles.map { it.first }.toSet())
        h.coordinator.stop()
    }

    @Test
    fun mediaChanges_emission_pullsNewHotMedia() = runTest {
        val media = FakeMetadataRepository()
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val h = harness(media = media, mediaChanges = changes, mediaMaxBytes = 1_000L)
        h.coordinator.start(this)
        runCurrent()
        assertTrue(h.router.startedFiles.isEmpty())

        val subject = MetadataSubject.Account(mediaOwner)
        media.replace(subject, RoomId.GLOBAL, emptyList(), listOf(hotMedia(smallImage)))
        changes.emit(Unit)
        runCurrent()

        assertEquals(
            setOf(smallImage to false),
            h.router.startedFiles.toSet(),
            "the start sweep may re-arm the same row"
        )
        h.coordinator.stop()
    }

    private class RecordingFileRouter(
        val startedFiles: MutableList<Pair<FileId, Boolean>> = mutableListOf(),
        val abortedFiles: MutableList<FileId> = mutableListOf(),
        val events: MutableSharedFlow<FileEvent> = MutableSharedFlow(extraBufferCapacity = 64),
    ) : NoopFileCarrier() {
        val files: FileCarrier get() = this
        override val fileEvents: Flow<FileEvent> = events

        override suspend fun startFilePull(fileId: FileId, immediate: Boolean) {
            startedFiles += fileId to immediate
        }

        override suspend fun abortLargeFile(
            fileId: FileId,
            reason: LargeFileAbortReason
        ) {
            abortedFiles += fileId
        }
    }

    private class FakePipeline : InboundMessagePipeline {
        private val flow = MutableSharedFlow<IngestResult>(extraBufferCapacity = 64)
        override val ingestResults: Flow<IngestResult> = flow
        suspend fun emit(result: IngestResult) {
            flow.emit(result)
        }

        override fun start(scope: CoroutineScope) = Unit
    }

}
