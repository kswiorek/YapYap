package org.yapyap.orchestrator.runtime.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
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
import org.yapyap.orchestrator.file.io.JvmFileAccess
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
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.NoopFileCarrier
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * The runtime facade: the large-file download/cancel decision is local (DECLINED, re-openable)
 * and never touches the wire by itself. Download and cancel run through the real pull coordinator
 * and receive engine, the only writers of the tables they change.
 */
class FileTransferServiceTest {

    private val fileId = FileId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    private val senderAccount = AccountId("facade-sender")
    private val roomId = RoomId(Uuid.random())
    private val now = epochSeconds(10_000L)

    private class Harness(
        val service: DefaultFileTransferService,
        val receives: DefaultFileReceiveStore,
        val descriptors: DefaultFileDescriptorStore,
        val pending: DefaultPendingFilePullStore,
        val messages: DefaultMessageRepository,
        val rooms: DefaultRoomRepository,
        val router: RecordingFacadeRouter,
        val messageId: MessageId,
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

    private suspend fun harness(files: FileAccess = JvmFileAccess()): Harness {
        val db = openMemoryDatabase().database
        val clock = FakeClock(now)
        val receives = DefaultFileReceiveStore(db)
        val descriptors = DefaultFileDescriptorStore(db)
        val pending = DefaultPendingFilePullStore(db)
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val router = RecordingFacadeRouter()
        val work = Path(SystemTemporaryDirectory.toString(), "yapyap-facade-${MessageId(Uuid.random())}")
        val config = MutableStateFlow(OrchestratorConfig())
        val crypto = DefaultCryptoProvider()
        val storeDir = Path(work.toString(), "store")
        val fileStore = DefaultFileStore(descriptors, crypto, files, storeDir, clock)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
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
            messages = messages,
            fileCarrier = router.files,
            pipeline = NoIngest,
            receiveEvents = emptyFlow(),
            config = config,
            clock = clock,
        )
        val service = DefaultFileTransferService(
            receives = receives,
            descriptors = descriptors,
            files = files,
            control = coordinator,
            store = fileStore,
        )
        val mid = MessageId(Uuid.random())
        return Harness(service, receives, descriptors, pending, messages, rooms, router, mid)
    }

    private object NoIngest : InboundMessagePipeline {
        override val ingestResults: Flow<IngestResult> = emptyFlow()
        override fun start(scope: CoroutineScope) = Unit
    }

    private suspend fun Harness.storeMessage(payload: DagPayload.Text) {
        rooms.ensureRoomExists(roomId, RoomType.TEXT_CHANNEL, "t")
        messages.insert(
            payload,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
    }

    private fun readyRow() = FileReceiveRow(
        fileId = fileId, status = FileReceiveStatus.READY, totalBytes = 1_000L,
        contiguousBytes = 1_000L, blockSize = 1024 * 1024, blockHashes = emptyList(),
        fileName = "a.bin", mimeType = null, hashMismatches = 0,
        originMessageId = null,
        createdAt = now, updatedAt = now,
    )

    private fun heldDescriptor(source: FileSource) = FileDescriptor(
        fileId = fileId, fileName = "a.bin", mimeType = null, totalBytes = 1_000L,
        blockSize = 1024 * 1024, blockHashes = emptyList(),
        storage = FileStorage.REFERENCE, source = source, status = FileDescriptorStatus.HELD,
        createdAt = now, lastAccessAt = now,
    )

    @Test
    fun cancelDownload_withoutRow_recordsDeclinedFromAttachment() = runTest {
        val h = harness()
        val payload = DagPayload.Text(
            messageId = h.messageId, roomId = roomId, senderAccountId = senderAccount,
            authorDeviceId = PeerId("facade-author-device"), prevIds = emptyList(),
            createdAt = now, text = "big",
            attachments = listOf(
                DagPayload.Attachment(
                    fileId,
                    "huge.bin",
                    "application/octet-stream",
                    300L * 1024 * 1024
                )
            ),
        )
        h.storeMessage(payload)

        h.service.cancelDownload(fileId)

        val row = assertNotNull(h.receives.find(fileId))
        assertEquals(FileReceiveStatus.DECLINED, row.status)
        assertEquals(300L * 1024 * 1024, row.totalBytes)
        assertNull(h.pending.find(fileId))
        // Abort is best-effort even with no live fetch.
        assertEquals(listOf(fileId), h.router.aborted)
        assertTrue(h.router.started.isEmpty())
    }

    @Test
    fun downloadFile_afterCancel_dropsRowAndStartsPull() = runTest {
        val h = harness()
        val payload = DagPayload.Text(
            messageId = h.messageId, roomId = roomId, senderAccountId = senderAccount,
            authorDeviceId = PeerId("facade-author-device"), prevIds = emptyList(),
            createdAt = now, text = "big",
            attachments = listOf(DagPayload.Attachment(fileId, "huge.bin", null, 300L * 1024 * 1024)),
        )
        h.storeMessage(payload)
        h.service.cancelDownload(fileId)
        assertNotNull(h.receives.find(fileId))

        h.service.downloadFile(fileId)

        assertNull(h.receives.find(fileId), "DECLINED removed so PULL_OK can create the row")
        assertEquals(PendingFilePullStatus.PENDING, h.pending.find(fileId)?.status)
        assertEquals(listOf(fileId to true), h.router.started, "a user download asks at once")
    }

    @Test
    fun downloadFile_whenReady_isNoop() = runTest {
        val h = harness()
        h.receives.upsert(readyRow())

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
    fun receiveState_reflectsDeclined() = runTest {
        val h = harness()
        val payload = DagPayload.Text(
            messageId = h.messageId, roomId = roomId, senderAccountId = senderAccount,
            authorDeviceId = PeerId("facade-author-device"), prevIds = emptyList(),
            createdAt = now, text = "big",
            attachments = listOf(DagPayload.Attachment(fileId, "huge.bin", null, 300L * 1024 * 1024)),
        )
        h.storeMessage(payload)
        h.service.cancelDownload(fileId)

        val snapshot = assertNotNull(h.service.receiveState(fileId))
        assertEquals(FileReceiveStatus.DECLINED, snapshot.status)
        assertNull(h.service.localFile(fileId))
    }

    @Test
    fun localFile_heldContentUri_returnsTheUri() = runTest {
        val uri = "content://media/picker/0/com.android.providers.media.photopicker/media/42"
        val h = harness(
            files = object : FileAccess by JvmFileAccess() {
                override suspend fun size(source: FileSource): Long? = 1_000L
            },
        )
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri(uri)))

        assertEquals(
            FileSource.ContentUri(uri),
            h.service.localFile(fileId),
            "a sent content URI is opened through the same surface as a store copy",
        )
    }

    @Test
    fun localFile_heldSourceThatNoLongerExists_isNull() = runTest {
        val h = harness(
            files = object : FileAccess by JvmFileAccess() {
                override suspend fun size(source: FileSource): Long? = null
            },
        )
        h.receives.upsert(readyRow())
        h.descriptors.upsert(heldDescriptor(FileSource.ContentUri("content://media/picker/0/gone")))

        assertNull(h.service.localFile(fileId), "a source that no longer exists is not openable")
    }
}
