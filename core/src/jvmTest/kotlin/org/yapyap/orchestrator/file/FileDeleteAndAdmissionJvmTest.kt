package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.file.io.NioFileAccess
import org.yapyap.orchestrator.file.receive.ReceiveEngine
import org.yapyap.orchestrator.file.receive.ReceivePaths
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.blockSizeFor
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileCancelReason
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FileReceiveEnd
import org.yapyap.routing.file.port.FileRefusalReason
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.NoopFileCarrier
import org.yapyap.testfixtures.TempDirs
import org.yapyap.testfixtures.TestFileIds
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.importHeld
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

/**
 * Step 4 gates (orchestrator-cleanup.md §3): admission follows the pull row, the user's download,
 * cancel and delete, and the recovery of a delete that crashed mid-way.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FileDeleteAndAdmissionJvmTest {
    private val tempDirs = TempDirs()

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()


    private val crypto = DefaultCryptoProvider()
    private val files = NioFileAccess()

    private class Backend(
        val db: YapYapDatabase,
        val work: Path,
        val incoming: Path,
        val store: Path,
    )

    private class Harness(
        val backend: Backend,
        val engine: ReceiveEngine,
        val coordinator: DefaultFilePullCoordinator,
        val receives: FileReceiveStore,
        val descriptors: FileDescriptorStore,
        val pulls: PendingFilePullStore,
        val fileStore: FileStore,
        val carrier: RecordingCarrier,
        val pipeline: FakePipeline,
        val clock: FakeClock,
    )

    private suspend fun newBackend(prefix: String = "yapyap-gate"): Backend {
        val work = tempDirs.create(prefix)
        val incoming = Path(work.toString(), "incoming")
        val store = Path(work.toString(), "store")
        files.createDirectories(incoming)
        files.createDirectories(store)
        return Backend(openMemoryDatabase().database, work, incoming, store)
    }

    private suspend fun TestScope.harness(
        backend: Backend? = null,
        config: OrchestratorConfig = OrchestratorConfig(),
        access: FileAccess = files,
        media: FakeMetadataRepository = FakeMetadataRepository(),
    ): Harness {
        val b = backend ?: newBackend()
        val clock = FakeClock(epochSeconds(10_000L))
        // Unconfined: SQLDelight's driver work runs eagerly instead of racing the scheduler.
        val io = UnconfinedTestDispatcher(testScheduler)
        val receives = DefaultFileReceiveStore(b.db, io)
        val descriptors = DefaultFileDescriptorStore(b.db, io)
        val pulls = DefaultPendingFilePullStore(b.db, io)
        val configFlow = MutableStateFlow(config)
        val fileStore = DefaultFileStore(descriptors, crypto, access, b.store, clock)
        val engine = ReceiveEngine(
            receives = receives,
            descriptors = descriptors,
            pullRows = pulls,
            crypto = crypto,
            files = access,
            paths = ReceivePaths(b.incoming),
            config = configFlow,
            fileStore = fileStore,
            clock = clock,
        )
        val carrier = RecordingCarrier()
        val pipeline = FakePipeline()
        val coordinator = DefaultFilePullCoordinator(
            pending = pulls,
            receives = receives,
            descriptors = descriptors,
            control = engine,
            fileStore = fileStore,
            fileCarrier = carrier,
            pipeline = pipeline,
            receiveEvents = engine.receiveEvents,
            config = configFlow,
            media = media,
            rooms = FakeRoomRepository(),
            localIdentity = FakeLocalIdentity(AccountId("local")),
            mediaChanges = emptyFlow(),
            mediaMaxBytes = MutableStateFlow(Long.MAX_VALUE),
            clock = clock,
            timeSource = TestTimeSource(),
        )
        engine.recoverNow(clock.now())
        return Harness(b, engine, coordinator, receives, descriptors, pulls, fileStore, carrier, pipeline, clock)
    }

    // -- Admission -------------------------------------------------------------

    @Test
    fun offerWithoutPullRow_isRefused_thenTheIngestPullLetsItIn() = runTest {
        val h = harness()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)

        val refused = h.engine.checkOffer(manifest)
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(refused).reason,
            "an OFFER with no receive and no pull row is unwanted",
        )
        assertNull(h.receives.find(manifest.fileId), "the refused OFFER writes nothing")

        h.coordinator.start(this)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(manifest, totalBytes = 4096)))
        advanceTimeBy(1.seconds)
        runCurrent()

        val pull = assertNotNull(h.pulls.find(manifest.fileId), "the small attachment's ingest asks")
        assertEquals(PendingFilePullStatus.PENDING, pull.status)
        assertEquals(listOf(manifest.fileId to false), h.carrier.started, "the automatic pull waits the push window")
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(manifest.fileId)?.status)
        h.coordinator.stop()
    }

    @Test
    fun offerForHotMedia_isRefusedUntilTheMediaPullOpensItsRow() = runTest {
        val media = FakeMetadataRepository()
        val h = harness(media = media)
        val manifest = manifestFor(bytesFor(4096))
        val owner = AccountId("media-owner")
        val subject = MetadataSubject.Account(owner)
        media.replace(
            subject, RoomId.GLOBAL, emptyList(),
            listOf(
                StoredMediaRef(
                    subject, RoomId.GLOBAL, "avatar",
                    MediaRef(manifest.fileId, "image/png", manifest.totalBytes, null),
                ),
            ),
        )

        assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(manifest), "a pushed OFFER with no pull row is unwanted")

        h.coordinator.start(this)
        runCurrent()

        assertEquals(PendingFilePullStatus.PENDING, h.pulls.find(manifest.fileId)?.status)
        assertEquals(setOf(manifest.fileId to false), h.carrier.started.toSet())
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(manifest))
        h.coordinator.stop()
    }

    @Test
    fun offerAboveAutoDownload_isRefused_untilDownloadFileCreatesThePullRow() = runTest {
        val h = harness(config = OrchestratorConfig(autoDownloadMaxBytes = 1024L))
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)

        h.coordinator.start(this)
        runCurrent()
        h.pipeline.emit(IngestResult.Inserted(textMessage(manifest, totalBytes = 4096)))
        advanceTimeBy(1.seconds)
        runCurrent()

        assertNull(h.pulls.find(manifest.fileId), "above the limit nothing is asked before the click")
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(manifest)).reason,
        )
        assertNull(h.receives.find(manifest.fileId), "the bypass must not leave a receive row")

        h.coordinator.downloadFile(manifest.fileId)

        assertEquals(PendingFilePullStatus.PENDING, h.pulls.find(manifest.fileId)?.status)
        assertEquals(listOf(manifest.fileId to true), h.carrier.started, "the click asks at once")
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(manifest.fileId)?.status)
        h.coordinator.stop()
    }

    @Test
    fun cancelDownload_makesALateRelayCopyRefused() = runTest {
        val h = harness()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)
        h.pulls.upsertPending(manifest.fileId, h.clock.now())
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(manifest))
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(manifest.fileId)?.status)

        h.coordinator.cancelDownload(manifest.fileId)

        assertEquals(listOf(manifest.fileId), h.carrier.aborted)
        assertNull(h.pulls.find(manifest.fileId), "the pull row drops")
        assertEquals(FileReceiveStatus.DECLINED, h.receives.find(manifest.fileId)?.status)
        assertNull(files.fileSize(part(h, manifest.fileId)), "the .part is dropped")
        // A relay copy still in flight after the decline: the fetch path sees an ended receive.
        assertIs<FileAppendResult.Ended>(h.engine.append(manifest.fileId, 0, bytes))
        // A fresh OFFER does not resurrect a DECLINED receive either.
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(manifest)).reason,
        )
    }

    // -- Delete ----------------------------------------------------------------

    @Test
    fun deleteFile_refusesOffers_thenDownloadFileRemovesTheMarkerAndLetsItIn() = runTest {
        val h = harness()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)
        val source = writeSource(h, "gate.bin", bytes)
        val held = h.fileStore.importHeld(FileSource.LocalPath(source), "gate.bin", null, keepCopy = true)

        h.coordinator.deleteFile(held.manifest.fileId)

        val marker = assertNotNull(h.descriptors.findById(held.manifest.fileId), "the delete leaves a marker")
        assertEquals(FileDescriptorStatus.DELETED, marker.status)
        assertFalse(files.exists((held.source as FileSource.LocalPath).path), "the copy's bytes go")
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(manifest)).reason,
            "a deleted file is never mistaken for a missing one",
        )

        h.coordinator.downloadFile(held.manifest.fileId)

        assertNull(h.descriptors.findById(held.manifest.fileId), "downloadFile removes the DELETED marker")
        assertEquals(PendingFilePullStatus.PENDING, h.pulls.find(held.manifest.fileId)?.status)
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(manifest))
    }

    @Test
    fun deleteFile_copyRemovesItsBytes_referenceKeepsTheOriginal() = runTest {
        val h = harness()
        val copyBytes = bytesFor(4096)
        val copySource = writeSource(h, "copy.bin", copyBytes)
        val copy = h.fileStore.importHeld(FileSource.LocalPath(copySource), "copy.bin", null, keepCopy = true)
        val copyPath = (copy.source as FileSource.LocalPath).path

        h.coordinator.deleteFile(copy.manifest.fileId)

        assertEquals(FileDescriptorStatus.DELETED, h.descriptors.findById(copy.manifest.fileId)?.status)
        assertFalse(files.exists(copyPath), "a COPY loses its bytes on delete")

        val referenceBytes = bytesFor(4096, seed = 1)
        val referenceSource = writeSource(h, "mine.bin", referenceBytes)
        val reference =
            h.fileStore.importHeld(FileSource.LocalPath(referenceSource), "mine.bin", null, keepCopy = false)
        assertEquals(FileStorage.REFERENCE, reference.storage)

        h.coordinator.deleteFile(reference.manifest.fileId)

        assertEquals(FileDescriptorStatus.DELETED, h.descriptors.findById(reference.manifest.fileId)?.status)
        assertTrue(files.exists(referenceSource), "a REFERENCE's original is never deleted")
    }

    @Test
    fun deleteFile_answersTheTransferAuthorsWithDeclined() = runTest {
        val h = harness()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)
        val held = h.fileStore.importHeld(
            FileSource.LocalPath(writeSource(h, "cancel.bin", bytes)),
            "cancel.bin",
            null,
            keepCopy = true,
        )
        assertEquals(held.manifest.fileId, manifest.fileId)
        // The same file is arriving: a live receive row, its `.part` and a staged chunk must go too.
        h.receives.upsert(receiveRow(manifest, FileReceiveStatus.IN_FLIGHT))
        h.receives.stageChunks(
            manifest.fileId,
            listOf(StagedRange(0L, 100L, ByteArray(100))),
            FileReceiveStatus.IN_FLIGHT,
            h.clock.now(),
        )
        files.openAppendWriter(part(h, manifest.fileId), null)
            .use { it.write(ByteArray(100)); it.flushAndSync() }
        h.pulls.upsertPending(manifest.fileId, h.clock.now())

        h.coordinator.deleteFile(held.manifest.fileId)

        assertEquals(listOf(held.manifest.fileId), h.carrier.aborted, "a live large pull is aborted")
        val expectedEnds: List<Pair<FileId, FileReceiveEnd>> =
            listOf(held.manifest.fileId to FileReceiveEnd.Cancelled(FileCancelReason.DECLINED))
        assertEquals(expectedEnds, h.carrier.ends, "the senders free their transfers")
        assertNull(h.pulls.find(held.manifest.fileId), "the pull row drops")
        assertNull(h.receives.find(held.manifest.fileId), "the live receive row drops")
        assertTrue(h.receives.stagedRefsByFile(held.manifest.fileId).isEmpty(), "its staged rows drop")
        assertNull(files.fileSize(part(h, manifest.fileId)), "and its .part")
    }

    @Test
    fun deleteFile_whenTheCopyBytesDeletionFails_stillDropsTheReceiveAndKeepsTheMarker() = runTest {
        val backend = newBackend()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)
        val copyPath = Path(backend.store.toString(), manifest.fileId.value)
        // Only the store copy fails to delete; the engine's `.part` cleanup still works.
        val failingDelete = object : FileAccess by files {
            override suspend fun delete(path: Path, mustExist: Boolean) {
                if (path == copyPath) throw IOException("disk failed")
                files.delete(path, mustExist)
            }
        }
        val h = harness(backend = backend, access = failingDelete)
        val held = h.fileStore.importHeld(
            FileSource.LocalPath(writeSource(h, "stuck.bin", bytes)),
            "stuck.bin",
            null,
            keepCopy = true,
        )
        assertEquals(manifest.fileId, held.manifest.fileId)
        assertEquals(copyPath, (held.source as FileSource.LocalPath).path)
        h.receives.upsert(receiveRow(manifest, FileReceiveStatus.IN_FLIGHT))
        h.receives.stageChunks(
            manifest.fileId,
            listOf(StagedRange(0L, 100L, ByteArray(100))),
            FileReceiveStatus.IN_FLIGHT,
            h.clock.now(),
        )
        files.openAppendWriter(part(h, manifest.fileId), null)
            .use { it.write(ByteArray(100)); it.flushAndSync() }

        h.coordinator.deleteFile(held.manifest.fileId)

        assertEquals(
            FileDescriptorStatus.DELETED,
            h.descriptors.findById(held.manifest.fileId)?.status,
            "the marker is written before the bytes, so a disk error cannot leave it HELD",
        )
        assertTrue(files.exists(copyPath), "the failed deletion leaves the bytes for the startup repair")
        assertEquals(listOf(held.manifest.fileId), h.carrier.aborted, "the transfer is still aborted")
        val expectedEnds: List<Pair<FileId, FileReceiveEnd>> =
            listOf(held.manifest.fileId to FileReceiveEnd.Cancelled(FileCancelReason.DECLINED))
        assertEquals(expectedEnds, h.carrier.ends, "the authors are still answered")
        assertNull(h.receives.find(held.manifest.fileId), "the receive row is still dropped")
        assertTrue(h.receives.stagedRefsByFile(held.manifest.fileId).isEmpty(), "and its staged rows")
        assertNull(files.fileSize(part(h, manifest.fileId)), "and its .part")
    }

    @Test
    fun deleteFile_withoutDescriptor_isANoop() = runTest {
        val h = harness()
        val unknown = FileId("ab".repeat(32))

        h.coordinator.deleteFile(unknown)

        assertNull(h.descriptors.findById(unknown))
        assertNull(h.receives.find(unknown))
        assertNull(h.pulls.find(unknown))
        assertTrue(h.carrier.aborted.isEmpty(), "nothing was being transferred")
        assertTrue(h.carrier.ends.isEmpty(), "no author is answered for a file we never held")
    }

    @Test
    fun recover_repairsADeletedDescriptorWithLeftoverReceiveAndPart() = runTest {
        val h = harness()
        val bytes = bytesFor(4096)
        val manifest = manifestFor(bytes)
        val storePath = Path(h.backend.store.toString(), manifest.fileId.value)
        files.openAppendWriter(storePath, null).use { it.write(bytes); it.flushAndSync() }
        // The crash left the copy's bytes, a receive row, its .part and a staged chunk behind.
        h.descriptors.upsert(
            FileDescriptor(
                manifest = FileManifest(
                    manifest.fileId,
                    manifest.totalBytes,
                    manifest.blockSize,
                    manifest.blockHashes,
                    "deleted.bin",
                    null
                ),
                storage = FileStorage.COPY,
                source = FileSource.LocalPath(storePath),
                status = FileDescriptorStatus.DELETED,
                createdAt = h.clock.now(),
            )
        )
        h.receives.upsert(receiveRow(manifest, FileReceiveStatus.IN_FLIGHT))
        h.receives.stageChunks(
            manifest.fileId,
            listOf(StagedRange(0L, 100L, ByteArray(100))),
            FileReceiveStatus.IN_FLIGHT,
            h.clock.now(),
        )
        files.openAppendWriter(part(h, manifest.fileId), null)
            .use { it.write(ByteArray(100)); it.flushAndSync() }

        // A restart's engine repairs it before ingest accepts calls.
        val restarted = harness(backend = h.backend)
        restarted.engine.recoverNow(restarted.clock.now())

        assertNull(restarted.receives.find(manifest.fileId), "the leftover receive row is dropped")
        assertTrue(restarted.receives.stagedRefsByFile(manifest.fileId).isEmpty(), "staged rows are dropped")
        assertNull(
            files.fileSize(part(restarted, manifest.fileId)),
            "the .part is dropped",
        )
        assertNull(files.fileSize(storePath), "the store retries the copy-bytes deletion")
        assertEquals(FileDescriptorStatus.DELETED, restarted.descriptors.findById(manifest.fileId)?.status)
    }

    // -- Point 15 and the undo --------------------------------------------------

    @Test
    fun downloadFile_onAnInFlightOrStalledReceive_isANoop() = runTest {
        val h = harness()
        val inFlight = manifestFor(bytesFor(4096, seed = 2))
        val stalled = manifestFor(bytesFor(4096, seed = 3))
        h.receives.upsert(receiveRow(inFlight, FileReceiveStatus.IN_FLIGHT))
        h.receives.upsert(receiveRow(stalled, FileReceiveStatus.STALLED))

        h.coordinator.downloadFile(inFlight.fileId)
        h.coordinator.downloadFile(stalled.fileId)

        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(inFlight.fileId)?.status, "in-flight is left alone")
        assertEquals(FileReceiveStatus.STALLED, h.receives.find(stalled.fileId)?.status, "a stall re-asks by itself")
        assertNull(h.pulls.find(inFlight.fileId))
        assertNull(h.pulls.find(stalled.fileId))
        assertTrue(h.carrier.started.isEmpty(), "no pull restarts for a file already arriving")
    }

    @Test
    fun downloadFile_clearsDeclinedNoSpaceAndFailedReceives() = runTest {
        val h = harness()
        val declined = manifestFor(bytesFor(4096, seed = 4))
        val noSpace = manifestFor(bytesFor(4096, seed = 6))
        val failed = manifestFor(bytesFor(4096, seed = 5))
        h.receives.upsert(receiveRow(declined, FileReceiveStatus.DECLINED))
        h.receives.upsert(receiveRow(noSpace, FileReceiveStatus.NO_SPACE))
        h.receives.upsert(receiveRow(failed, FileReceiveStatus.FAILED))

        h.coordinator.downloadFile(declined.fileId)
        h.coordinator.downloadFile(noSpace.fileId)
        h.coordinator.downloadFile(failed.fileId)

        assertNull(h.receives.find(declined.fileId), "a DECLINED row is cleared")
        assertNull(h.receives.find(noSpace.fileId), "a NO_SPACE row is cleared")
        assertNull(h.receives.find(failed.fileId), "a FAILED row is cleared")
        for (ended in listOf(declined, noSpace, failed)) {
            assertEquals(PendingFilePullStatus.PENDING, h.pulls.find(ended.fileId)?.status)
        }
        assertEquals(
            listOf(declined.fileId to true, noSpace.fileId to true, failed.fileId to true),
            h.carrier.started,
            "every download asks at once",
        )
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(declined))
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(noSpace))
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(failed))
    }

    // -- checkOffer's state table ----------------------------------------------

    @Test
    fun checkOffer_deletedBeforeHeld_activeContinues_endedRefused() = runTest {
        val h = harness()
        val total = 4096L

        // DELETED is checked first and refused, even with a READY receive row still around.
        val deleted = manifestFor(bytesFor(total.toInt(), seed = 6))
        h.descriptors.upsert(
            FileDescriptor(
                manifest = FileManifest(
                    deleted.fileId,
                    total,
                    deleted.blockSize,
                    deleted.blockHashes,
                    "deleted.bin",
                    null
                ),
                storage = FileStorage.COPY,
                source = FileSource.LocalPath(Path("/nowhere/gone.bin")),
                status = FileDescriptorStatus.DELETED,
                createdAt = h.clock.now(),
            )
        )
        h.receives.upsert(receiveRow(deleted, FileReceiveStatus.READY))
        assertEquals(
            FileRefusalReason.NOT_RETRYABLE,
            assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(deleted)).reason,
        )

        // HELD answers AlreadyReady.
        val held = manifestFor(bytesFor(total.toInt(), seed = 7))
        h.fileStore.importHeld(
            FileSource.LocalPath(writeSource(h, "held.bin", bytesFor(total.toInt(), seed = 7))),
            "held.bin",
            null,
            keepCopy = true,
        )
        assertIs<FileOfferVerdict.AlreadyReady>(h.engine.checkOffer(held))

        // An active receive continues (no second reservation).
        val active = manifestFor(bytesFor(total.toInt(), seed = 8))
        h.pulls.upsertPending(active.fileId, h.clock.now())
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(active))
        assertIs<FileOfferVerdict.Accept>(h.engine.checkOffer(active))
        assertEquals(FileReceiveStatus.IN_FLIGHT, h.receives.find(active.fileId)?.status)

        // DECLINED, NO_SPACE and FAILED are refused even when a pull row exists.
        for (status in listOf(FileReceiveStatus.DECLINED, FileReceiveStatus.NO_SPACE, FileReceiveStatus.FAILED)) {
            val ended = manifestFor(bytesFor(total.toInt(), seed = 9 + status.ordinal))
            h.pulls.upsertPending(ended.fileId, h.clock.now())
            h.receives.upsert(receiveRow(ended, status))
            assertEquals(
                FileRefusalReason.NOT_RETRYABLE,
                assertIs<FileOfferVerdict.Refuse>(h.engine.checkOffer(ended)).reason,
                "$status is terminal until the user downloads again",
            )
        }
    }

    // -- Helpers ---------------------------------------------------------------

    private fun bytesFor(totalBytes: Int, seed: Int = 0): ByteArray =
        ByteArray(totalBytes) { ((it * 7) + seed).toByte() }

    private suspend fun manifestFor(bytes: ByteArray, fileName: String = "gate.bin"): FileManifest {
        val totalBytes = bytes.size.toLong()
        val blockSize = blockSizeFor(totalBytes)
        val hashes = TestFileIds.blockHashesForBytes(crypto, bytes, blockSize)
        val fileId = FileIds.fileIdForBlocks(crypto, totalBytes, blockSize, hashes)
        return FileManifest(
            fileId = fileId,
            totalBytes = totalBytes,
            blockSize = blockSize,
            blockHashes = hashes,
            fileName = fileName,
            mimeType = null,
        )
    }

    private fun receiveRow(manifest: FileManifest, status: FileReceiveStatus) = FileReceiveRow(
        manifest = FileManifest(
            manifest.fileId,
            manifest.totalBytes,
            manifest.blockSize,
            manifest.blockHashes,
            manifest.fileName,
            manifest.mimeType
        ),
        status = status,
        contiguousBytes = 0L,
        hashMismatches = 0,
        createdAt = epochSeconds(10_000L),
        updatedAt = epochSeconds(10_000L),
    )

    private suspend fun writeSource(h: Harness, name: String, bytes: ByteArray): Path {
        val path = Path(h.backend.work.toString(), name)
        files.openAppendWriter(path, null).use { it.write(bytes); it.flushAndSync() }
        return path
    }

    private fun part(h: Harness, fileId: FileId): Path =
        Path(h.backend.incoming.toString(), "${fileId.value}.part")

    private fun textMessage(manifest: FileManifest, totalBytes: Long) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = RoomId(Uuid.random()),
        senderAccountId = AccountId("gate-sender"),
        authorDeviceId = PeerId("gate-device"),
        prevIds = emptyList(),
        createdAt = epochSeconds(10_000L),
        text = "here",
        attachments = listOf(
            MessageAttachment(manifest.fileId, manifest.fileName, manifest.mimeType, totalBytes)
        ),
    )

    private class FakePipeline : InboundMessagePipeline {
        private val flow = MutableSharedFlow<IngestResult>(extraBufferCapacity = 64)
        override val ingestResults: Flow<IngestResult> = flow
        suspend fun emit(result: IngestResult) {
            flow.emit(result)
        }

        override fun start(scope: CoroutineScope) = Unit
    }

    private class RecordingCarrier : NoopFileCarrier() {
        val started = mutableListOf<Pair<FileId, Boolean>>()
        val aborted = mutableListOf<FileId>()
        val ends = mutableListOf<Pair<FileId, FileReceiveEnd>>()

        override val fileEvents: Flow<FileEvent> = MutableSharedFlow(extraBufferCapacity = 16)

        override suspend fun startFilePull(fileId: FileId, immediate: Boolean) {
            started += fileId to immediate
        }

        override suspend fun abortLargeFile(fileId: FileId, reason: LargeFileAbortReason) {
            aborted += fileId
        }

        override suspend fun endIncoming(fileId: FileId, end: FileReceiveEnd) {
            ends += fileId to end
        }
    }
}
