@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.runtime.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.DefaultFileDescriptorStore
import org.yapyap.orchestrator.file.DefaultFilePullCoordinator
import org.yapyap.orchestrator.file.DefaultFileReceiveStore
import org.yapyap.orchestrator.file.DefaultFileStore
import org.yapyap.orchestrator.file.DefaultPendingFilePullStore
import org.yapyap.orchestrator.file.FileDescriptor
import org.yapyap.orchestrator.file.FileDescriptorStatus
import org.yapyap.orchestrator.file.FileReceiveRow
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.orchestrator.file.PendingFilePullStatus
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.NoopFileCarrier
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * The runtime facade: what this device has of each file (FileState), the stored-files list and
 * the change feed; the download/cancel decision is local (DECLINED, re-openable) and never
 * touches the wire by itself. Download and cancel run through the real pull coordinator
 * and receive engine, the only writers of the tables they change.
 */
class FileTransferServiceTest {
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()


    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val now = epochSeconds(10_000L)

    private class Harness(
        val service: DefaultFileTransferService,
        val receives: DefaultFileReceiveStore,
        val descriptors: DefaultFileDescriptorStore,
        val pending: DefaultPendingFilePullStore,
        val messages: DefaultMessageRepository,
        val rooms: DefaultRoomRepository,
        val router: RecordingFacadeRouter,
    )

    private class RecordingFacadeRouter : NoopFileCarrier() {
        val files: FileCarrier get() = this
        val started = mutableListOf<Pair<FileId, Boolean>>()
        val aborted = mutableListOf<FileId>()

        override suspend fun startFilePull(fileId: FileId, immediate: Boolean) {
            started += fileId to immediate
        }

        override suspend fun abortLargeFile(
            fileId: FileId,
            reason: LargeFileAbortReason
        ) {
            aborted += fileId
        }
    }

    private suspend fun harness(files: FileAccess = NioFileAccess()): Harness {
        val db = openMemoryDatabase().database
        val clock = FakeClock(now)
        val receives = DefaultFileReceiveStore(db)
        val descriptors = DefaultFileDescriptorStore(db)
        val pending = DefaultPendingFilePullStore(db)
        val router = RecordingFacadeRouter()
        val work = tempDirs.create("yapyap-facade")
        val config = MutableStateFlow(OrchestratorConfig())
        val crypto = DefaultCryptoProvider()
        val storeDir = Path(work.toString(), "store")
        val fileStore = DefaultFileStore(descriptors, crypto, files, storeDir, clock)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
            pullRows = pending,
            crypto = crypto,
            files = files,
            paths = ReceivePaths(Path(work.toString(), "incoming")),
            config = config,
            fileStore = fileStore,
            clock = clock,
        )
        val coordinator = DefaultFilePullCoordinator(
            pending = pending,
            receives = receives,
            descriptors = descriptors,
            control = engine,
            fileStore = fileStore,
            fileCarrier = router.files,
            pipeline = NoIngest,
            receiveEvents = emptyFlow(),
            config = config,
            media = FakeMetadataRepository(),
            rooms = DefaultRoomRepository(db),
            localIdentity = FakeLocalIdentity(AccountId("local")),
            mediaChanges = emptyFlow(),
            mediaMaxBytes = MutableStateFlow(Long.MAX_VALUE),
            clock = clock,
        )
        // As the node's start does: recovery runs before anything is served.
        engine.recoverNow()
        val messages = DefaultMessageRepository(db)
        val service = DefaultFileTransferService(
            descriptors = descriptors,
            receives = receives,
            pulls = pending,
            messages = messages,
            files = files,
            control = coordinator,
            changes = listOf(descriptors, receives, pending),
        )
        return Harness(service, receives, descriptors, pending, messages, DefaultRoomRepository(db), router)
    }

    private object NoIngest : InboundMessagePipeline {
        override val ingestResults: Flow<IngestResult> = emptyFlow()
        override fun start(scope: CoroutineScope) = Unit
    }

    private fun readyRow() = FileReceiveRow(
        manifest = FileManifest(fileId, 1_000L, 1024 * 1024, emptyList(), "a.bin", null),
        status = FileReceiveStatus.READY,
        contiguousBytes = 1_000L,
        hashMismatches = 0,
        createdAt = now,
        updatedAt = now,
    )

    private fun declinedRow() = FileReceiveRow(
        manifest = FileManifest(fileId, 300L * 1024 * 1024, 1024 * 1024, emptyList(), "huge.bin", null),
        status = FileReceiveStatus.DECLINED,
        contiguousBytes = 0L,
        hashMismatches = 0,
        createdAt = now,
        updatedAt = now,
    )

    private fun receiveRow(
        status: FileReceiveStatus,
        contiguousBytes: Long = 0L,
        id: FileId = fileId,
        createdAt: kotlin.time.Instant = now,
    ) = FileReceiveRow(
        manifest = FileManifest(id, 1_000L, 1024 * 1024, emptyList(), "a.bin", null),
        status = status,
        contiguousBytes = contiguousBytes,
        hashMismatches = 0,
        createdAt = createdAt,
        updatedAt = createdAt,
    )

    private fun heldDescriptor(source: FileSource) = descriptor(source, FileDescriptorStatus.HELD)

    private fun descriptor(
        source: FileSource,
        status: FileDescriptorStatus,
        id: FileId = fileId,
        createdAt: kotlin.time.Instant = now,
    ) = FileDescriptor(
        manifest = FileManifest(id, 1_000L, 1024 * 1024, emptyList(), "a.bin", null),
        storage = FileStorage.REFERENCE,
        source = source,
        status = status,
        createdAt = createdAt,
    )

    @Test
    fun cancelDownload_withoutReceive_dropsThePullWithoutADeclinedRow() = runTest {
        val h = harness()
        h.pending.upsertPending(fileId, now)

        h.service.cancelDownload(fileId)

        assertNull(h.receives.find(fileId), "DECLINED is only a decision a receive actually made")
        assertNull(h.pending.find(fileId), "the pull row is dropped")
        // Abort is best-effort even with no live fetch.
        assertEquals(listOf(fileId), h.router.aborted)
        assertTrue(h.router.started.isEmpty())
    }

    @Test
    fun downloadFile_afterCancel_dropsRowAndStartsPull() = runTest {
        val h = harness()
        h.receives.upsert(declinedRow())
        assertNotNull(h.receives.find(fileId))

        h.service.downloadFile(fileId)

        assertNull(h.receives.find(fileId), "DECLINED removed so PULL_OK can create the row")
        assertEquals(PendingFilePullStatus.PENDING, h.pending.find(fileId)?.status)
        assertEquals(listOf(fileId to true), h.router.started, "a user download asks at once")
    }

    @Test
    fun downloadFile_whenReady_isNoop() = runTest {
        val h = harness(files = readableSources())
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/ready")))

        h.service.downloadFile(fileId)

        assertTrue(h.router.started.isEmpty(), "READY needs no request")
        assertEquals(FileReceiveStatus.READY, h.receives.find(fileId)?.status)
    }

    @Test
    fun cancelDownload_whenReady_keepsReady() = runTest {
        val h = harness()
        h.receives.upsert(readyRow())

        h.service.cancelDownload(fileId)

        assertEquals(FileReceiveStatus.READY, h.receives.find(fileId)?.status)
    }

    @Test
    fun fileState_neverSeen_isNotDownloaded() = runTest {
        assertEquals(FileState.NotDownloaded, harness().service.fileState(fileId))
    }

    @Test
    fun fileState_declined_isNotDownloaded() = runTest {
        val h = harness()
        h.receives.upsert(receiveRow(FileReceiveStatus.DECLINED))

        assertEquals(FileState.NotDownloaded, h.service.fileState(fileId))
    }

    @Test
    fun fileState_noSpace_isNoSpace() = runTest {
        val h = harness()
        h.receives.upsert(receiveRow(FileReceiveStatus.NO_SPACE))

        assertEquals(FileState.NoSpace, h.service.fileState(fileId))
    }

    @Test
    fun fileState_failed_isFailed() = runTest {
        val h = harness()
        h.receives.upsert(receiveRow(FileReceiveStatus.FAILED))

        assertEquals(FileState.Failed, h.service.fileState(fileId))
    }

    @Test
    fun fileState_inFlightAndStalled_areReceivingWithTheirPrefix() = runTest {
        val h = harness()
        h.receives.upsert(receiveRow(FileReceiveStatus.IN_FLIGHT, contiguousBytes = 400L))
        assertEquals(FileState.Receiving(400L, 1_000L, stalled = false), h.service.fileState(fileId))

        h.receives.updateStatus(fileId, FileReceiveStatus.STALLED, now)
        assertEquals(FileState.Receiving(400L, 1_000L, stalled = true), h.service.fileState(fileId))
    }

    @Test
    fun fileState_pullRowWithoutBytes_isRequesting() = runTest {
        val h = harness()
        h.pending.upsertPending(fileId, now)
        assertEquals(FileState.Requesting(unavailable = false), h.service.fileState(fileId))

        h.pending.setUnavailable(fileId, now)
        assertEquals(FileState.Requesting(unavailable = true), h.service.fileState(fileId))
    }

    @Test
    fun fileState_deletedMarker_isNotDownloaded() = runTest {
        val h = harness(files = readableSources())
        h.descriptors.upsert(descriptor(FileSource.ContentUri("content://x/1"), FileDescriptorStatus.DELETED))

        assertEquals(FileState.NotDownloaded, h.service.fileState(fileId), "a deleted file offers a plain download")
    }

    @Test
    fun fileState_heldContentUri_isAvailableWithTheUri() = runTest {
        val uri = "content://media/picker/0/com.android.providers.media.photopicker/media/42"
        val h = harness(files = readableSources())
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri(uri)))

        assertEquals(
            FileState.Available(FileSource.ContentUri(uri)),
            h.service.fileState(fileId),
            "a sent content URI is opened through the same surface as a store copy",
        )
    }

    @Test
    fun fileState_heldSourceThatNoLongerExists_isNotDownloaded() = runTest {
        val h = harness(files = missingSources())
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://media/picker/0/gone")))

        assertEquals(
            FileState.NotDownloaded,
            h.service.fileState(fileId),
            "a source that no longer exists is not openable"
        )
    }

    @Test
    fun downloadFile_heldButBytesGone_marksSourceLostAndPulls() = runTest {
        val h = harness(files = missingSources())
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.LocalPath(Path("/no/such/copy"))))

        h.service.downloadFile(fileId)

        assertEquals(FileDescriptorStatus.SOURCE_LOST, h.descriptors.findById(fileId)?.status)
        assertEquals(listOf(fileId to true), h.router.started, "bytes removed by hand are fetched again")
        assertEquals(FileState.Requesting(unavailable = false), h.service.fileState(fileId))
    }

    @Test
    fun downloadFile_heldAndReadable_isNoop() = runTest {
        val h = harness(files = readableSources())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        h.service.downloadFile(fileId)

        assertTrue(h.router.started.isEmpty())
        assertEquals(FileDescriptorStatus.HELD, h.descriptors.findById(fileId)?.status)
    }

    @Test
    fun storedFiles_listsHeldLostAndArriving_notDeleted_newestFirst() = runTest {
        val h = harness(files = readableSources())
        val held = FileId("a".repeat(64))
        val lost = FileId("b".repeat(64))
        val deleted = FileId("c".repeat(64))
        val arriving = FileId("d".repeat(64))
        h.descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/a"),
                FileDescriptorStatus.HELD,
                held,
                epochSeconds(1L)
            )
        )
        h.descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/b"),
                FileDescriptorStatus.SOURCE_LOST,
                lost,
                epochSeconds(2L)
            )
        )
        h.descriptors.upsert(
            descriptor(
                FileSource.ContentUri("content://x/c"),
                FileDescriptorStatus.DELETED,
                deleted,
                epochSeconds(3L)
            )
        )
        h.receives.upsert(
            receiveRow(
                FileReceiveStatus.IN_FLIGHT,
                contiguousBytes = 10L,
                id = arriving,
                createdAt = epochSeconds(4L)
            )
        )

        val stored = h.service.storedFiles()

        assertEquals(listOf(arriving, lost, held), stored.map { it.fileId })
        assertEquals(FileState.Receiving(10L, 1_000L, stalled = false), stored[0].state)
        assertNull(stored[0].storage, "a file still arriving uses no store copy yet")
        assertEquals(FileState.NotDownloaded, stored[1].state)
        assertEquals(FileState.Available(FileSource.ContentUri("content://x/a")), stored[2].state)
        assertEquals(FileStorage.REFERENCE, stored[2].storage)
    }

    @Test
    fun storedFiles_originIsTheEarliestMessageAttachingTheFile() = runTest {
        val h = harness(files = readableSources())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))
        val room = RoomId(Uuid.random())
        h.rooms.ensureRoomExists(room, RoomType.UNKNOWN, "")
        attach(h, room, AccountId("bob"), epochSeconds(2_000L))
        val earliest = attach(h, room, AccountId("alice"), epochSeconds(1_000L))

        val origin = assertNotNull(h.service.storedFiles().single().origin)

        assertEquals(FileOrigin(earliest, room, AccountId("alice"), epochSeconds(1_000L)), origin)
    }

    @Test
    fun storedFiles_withoutAMessage_hasNoOrigin() = runTest {
        val h = harness(files = readableSources())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        assertNull(h.service.storedFiles().single().origin, "a send still preparing has no message yet")
    }

    @Test
    fun fileChanges_namesTheFileOnEveryTableItsStateReadsFrom() = runTest {
        val h = harness()
        val seen = async(start = CoroutineStart.UNDISPATCHED) { h.service.fileChanges.take(3).toList() }
        // The merged feed subscribes each store in its own child: let them start before writing.
        runCurrent()

        h.pending.upsertPending(fileId, now)
        h.receives.upsert(receiveRow(FileReceiveStatus.IN_FLIGHT))
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://x/held")))

        assertEquals(listOf(fileId, fileId, fileId), seen.await())
    }

    private suspend fun attach(h: Harness, room: RoomId, sender: AccountId, at: kotlin.time.Instant): MessageId {
        val messageId = MessageId(Uuid.random())
        h.messages.insert(
            payload = DagPayload.Text(
                messageId = messageId,
                roomId = room,
                senderAccountId = sender,
                authorDeviceId = PeerId("attaching-device"),
                prevIds = emptyList(),
                createdAt = at,
                text = "",
                attachments = listOf(MessageAttachment(fileId, "a.bin", null, 1_000L)),
                authorSignature = byteArrayOf(0x01),
            ),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return messageId
    }

    private fun readableSources(): FileAccess = object : FileAccess by NioFileAccess() {
        override suspend fun size(source: FileSource): Long = 1_000L
    }

    private fun missingSources(): FileAccess = object : FileAccess by NioFileAccess() {
        override suspend fun size(source: FileSource): Long? = null
    }
}
