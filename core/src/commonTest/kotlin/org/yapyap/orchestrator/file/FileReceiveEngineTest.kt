package org.yapyap.orchestrator.file

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.io.files.Path
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.protocol.FileId
import org.yapyap.protocol.envelopes.FileCancelReason
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FileRefusalReason
import org.yapyap.testfixtures.TestFiles
import org.yapyap.testfixtures.importHeld
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Admission wants every file: these tests exercise the receive mechanics, and the pull-row gate
 * has its own suite ([FileDeleteAndAdmissionTest]).
 */
private class WantedPullRows : PendingFilePullReader {
    override suspend fun find(fileId: FileId) =
        PendingFilePull(fileId, PendingFilePullStatus.PENDING, Instant.DISTANT_PAST)
}

private class InjectedCrash(step: String) : RuntimeException("injected crash before $step")

/** Throws before [crashAt] once, as if the process died there; everything before it is durable. */
private class CrashingReceiveStore(
    private val delegate: FileReceiveStore,
    private val crashAt: String,
) : FileReceiveStore by delegate {
    override suspend fun commitDrain(
        fileId: FileId,
        newP: Long,
        mismatches: Int,
        status: FileReceiveStatus,
        now: Instant
    ) {
        if (crashAt == "commitDrain") throw InjectedCrash(crashAt)
        delegate.commitDrain(fileId, newP, mismatches, status, now)
    }

    override suspend fun updateProgress(
        fileId: FileId,
        contiguousBytes: Long,
        mismatches: Int,
        status: FileReceiveStatus,
        now: Instant
    ) {
        if (crashAt == "updateProgress") throw InjectedCrash(crashAt)
        delegate.updateProgress(fileId, contiguousBytes, mismatches, status, now)
    }

    override suspend fun markReady(fileId: FileId, newP: Long, mismatches: Int, now: Instant) {
        if (crashAt == "markReady") throw InjectedCrash(crashAt)
        delegate.markReady(fileId, newP, mismatches, now)
    }
}

class FileReceiveEngineTest {
    private val world = FileWorld()

    @AfterTest
    fun closeWorld() = world.close()

    private val files get() = world.files
    private val receives get() = world.stores.fileReceives
    private val descriptors get() = world.stores.fileDescriptors

    private suspend fun TestScope.startEngine(
        receives: FileReceiveStore = world.stores.fileReceives,
        fileStore: FileStore = world.store,
    ) = world.startEngine(this, receives, fileStore, pullRows = WantedPullRows())

    private fun part(fileId: FileId): Path = world.paths.part(fileId)

    private fun storedBytes(fileId: FileId): ByteArray = TestFiles.read(Path(world.storeDir, fileId.value))

    private suspend fun heldBytes(fileId: FileId): ByteArray {
        val descriptor = assertNotNull(descriptors.findById(fileId), "descriptor")
        assertEquals(FileDescriptorStatus.HELD, descriptor.status)
        return TestFiles.read((descriptor.source as FileSource.LocalPath).path)
    }

    /** The real file store, except that the first adoption stops between itself and the READY mark. */
    private fun crashingAfterAdoption(): FileStore = object : FileStore by world.store {
        private var crashed = false

        override suspend fun adoptReceived(part: Path, manifest: FileManifest): Boolean {
            val adopted = world.store.adoptReceived(part, manifest)
            if (!crashed) {
                crashed = true
                throw InjectedCrash("adopt")
            }
            return adopted
        }
    }

    @Test
    fun mixedChunkings_completeOneFile() = runTest {
        val engine = startEngine()
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        var chunkA = 0L
        var chunkB = 512L * 1024
        while (chunkA < total || chunkB < total) {
            if (chunkA < total) {
                val end = minOf(chunkA + 256 * 1024, total)
                engine.ingest(fileId, chunkA, bytes.copyOfRange(chunkA.toInt(), end.toInt()))
                chunkA += 512 * 1024
            }
            if (chunkB < total) {
                val end = minOf(chunkB + 1024 * 1024, total)
                if (chunkB < end) {
                    engine.ingest(fileId, chunkB, bytes.copyOfRange(chunkB.toInt(), end.toInt()))
                }
                chunkB += 2 * 1024 * 1024
            }
        }
        var off = 0L
        while (off < total) {
            val end = minOf(off + 300 * 1024, total)
            engine.ingest(fileId, off, bytes.copyOfRange(off.toInt(), end.toInt()))
            off = end
        }

        engine.checkpoint()

        val row = receives.find(fileId)
        assertNotNull(row)
        assertEquals(FileReceiveStatus.READY, row.status)
        assertEquals(total, row.contiguousBytes)
        assertEquals(listOf(fileId), world.readyFiles)
        val descriptor = descriptors.findById(fileId)
        assertNotNull(descriptor)
        assertEquals(FileDescriptorStatus.HELD, descriptor.status)
        assertContentEquals(bytes, TestFiles.read((descriptor.source as FileSource.LocalPath).path))
    }

    @Test
    fun racingTransfer_hitsStagingBoundAndDefers() = runTest {
        world.config.value = OrchestratorConfig(maxStagedBytes = 1500, fileCheckpointBytes = 1024)
        val engine = startEngine()
        val total = 4L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        assertIs<FileIngestResult.Staged>(engine.ingest(fileId, 1024, bytes.copyOfRange(1024, 2048)))
        val deferred = engine.ingest(fileId, 2048, bytes.copyOfRange(2048, 3072))
        assertIs<FileIngestResult.Defer>(deferred)

        engine.ingest(fileId, 0, bytes.copyOfRange(0, 1024))
        engine.ingest(fileId, 3072, bytes.copyOfRange(3072, 4096))
        engine.checkpoint()
        assertEquals(2048L, receives.find(fileId)?.contiguousBytes)
        engine.ingest(fileId, 2048, bytes.copyOfRange(2048, 3072))
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
    }

    @Test
    fun crashBetweenAppendAndPCommit_truncatesTornTailAndRedrains() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        // Everything but the last byte: staged and ACKed, below the checkpoint threshold.
        assertIs<FileIngestResult.Staged>(engine.ingest(fileId, 0, bytes.copyOfRange(0, total.toInt() - 1)))

        // Crash torn: garbage past P with staged rows still present.
        files.openAppendWriter(part(fileId), null).use { it.write(ByteArray(100) { 9 }) }

        // Restart on the same DB and directories: the torn tail is cut, staged rows drain.
        engine.closeHandles()
        val restarted = startEngine()
        assertEquals(0L, files.fileSize(part(fileId)), "recovery truncates to P")
        assertIs<FileIngestResult.Ready>(
            restarted.ingest(
                fileId,
                total - 1,
                bytes.copyOfRange(total.toInt() - 1, total.toInt())
            )
        )

        val row = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.READY, row.status)
        assertEquals(total, row.contiguousBytes)
        assertEquals(listOf(fileId), world.readyFiles)
        assertContentEquals(bytes, storedBytes(fileId))
    }

    @Test
    fun crashAtEveryCheckpointStep_losesNothingAcked() = runTest {
        for ((index, step) in listOf("updateProgress", "move", "markReady", "adopt").withIndex()) {
            val total = 3L * 1024 * 1024
            val bytes = world.bytes(total.toInt(), seed = index)
            val manifest = world.manifestFor(bytes)
            val fileId = manifest.fileId
            files.onMove = { _, _ -> if (step == "move") throw InjectedCrash(step) }
            val engine = startEngine(
                receives = CrashingReceiveStore(receives, step),
                fileStore = if (step == "adopt") crashingAfterAdoption() else world.store,
            )
            engine.checkOffer(manifest)
            val acked = listOf(
                engine.ingest(fileId, 0, bytes.copyOfRange(0, 2 * 1024 * 1024)),
                engine.ingest(fileId, 2L * 1024 * 1024, bytes.copyOfRange(2 * 1024 * 1024, total.toInt())),
            )
            assertTrue(acked.none { it is FileIngestResult.Defer || it is FileIngestResult.Refused }, "$step: $acked")
            // The fault really fired: the completion stopped before READY.
            assertTrue(receives.find(fileId)?.status != FileReceiveStatus.READY, "$step: crashed before READY")

            // Restart without the fault: nothing ACKed is lost, the file completes and is held.
            engine.closeHandles()
            files.onMove = { _, _ -> }
            val restarted = startEngine()
            restarted.checkpoint()
            val row = assertNotNull(receives.find(fileId), step)
            assertEquals(FileReceiveStatus.READY, row.status, step)
            val descriptor = assertNotNull(descriptors.findById(fileId), "$step: descriptor")
            assertEquals(FileDescriptorStatus.HELD, descriptor.status, step)
            assertContentEquals(
                bytes,
                TestFiles.read((descriptor.source as FileSource.LocalPath).path),
                step
            )
            assertNull(files.fileSize(part(fileId)), "$step: no .part left")
        }
    }

    @Test
    fun crashInCommitDrain_onAnAdvancingDrain_resumesFromP() = runTest {
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        val engine = startEngine(receives = CrashingReceiveStore(receives, "commitDrain"))
        engine.checkOffer(manifest)
        // Below the byte threshold, so the ingest only stages; the checkpoint opens the drain.
        assertIs<FileIngestResult.Staged>(
            engine.ingest(fileId, 0, bytes.copyOfRange(0, 2 * 1024 * 1024)),
        )
        engine.checkpoint()
        assertTrue(receives.find(fileId)?.status != FileReceiveStatus.READY, "crashed before advance")

        // Restart without the fault: the durable staged rows drain, then the tail completes.
        engine.closeHandles()
        val restarted = startEngine()
        restarted.checkpoint()
        assertEquals(2L * 1024 * 1024, receives.find(fileId)?.contiguousBytes)
        restarted.ingest(fileId, 2L * 1024 * 1024, bytes.copyOfRange(2 * 1024 * 1024, total.toInt()))
        restarted.checkpoint()

        val row = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.READY, row.status)
        assertEquals(total, row.contiguousBytes)
        val descriptor = assertNotNull(descriptors.findById(fileId))
        assertEquals(FileDescriptorStatus.HELD, descriptor.status)
        assertContentEquals(bytes, TestFiles.read((descriptor.source as FileSource.LocalPath).path))
        assertNull(files.fileSize(part(fileId)), "no .part left")
    }

    @Test
    fun crashBetweenCheckpoints_resumesFromP() = runTest {
        val engine = startEngine()
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        engine.ingest(fileId, 0, bytes.copyOfRange(0, 1536 * 1024))
        engine.checkpoint()
        assertEquals(1536L * 1024, receives.find(fileId)?.contiguousBytes)

        engine.closeHandles()
        val restarted = startEngine()
        restarted.ingest(fileId, 1536L * 1024, bytes.copyOfRange(1536 * 1024, total.toInt()))
        restarted.checkpoint()

        val row = receives.find(fileId)
        assertNotNull(row)
        assertEquals(FileReceiveStatus.READY, row.status)
        val descriptor = assertNotNull(descriptors.findById(fileId))
        assertContentEquals(bytes, TestFiles.read((descriptor.source as FileSource.LocalPath).path))
    }

    @Test
    fun blockMismatch_keepsEarlierBlocks_thenCompletes() = runTest {
        val engine = startEngine()
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        engine.ingest(fileId, 0, bytes.copyOfRange(0, 2 * 1024 * 1024))
        val tampered = bytes.copyOfRange(2 * 1024 * 1024, total.toInt())
        tampered[0] = (tampered[0].toInt() xor 0xff).toByte()
        engine.ingest(fileId, 2L * 1024 * 1024, tampered)
        engine.checkpoint()

        val stalled = receives.find(fileId)
        assertNotNull(stalled)
        assertEquals(FileReceiveStatus.STALLED, stalled.status)
        assertEquals(2L * 1024 * 1024, stalled.contiguousBytes)
        assertEquals(1, stalled.hashMismatches)
        assertTrue(world.failedFiles.isEmpty(), "STALLED emits no Failed; authors are answered by the coordinator")
        val prefix = TestFiles.read(part(fileId)).copyOf(2 * 1024 * 1024)
        assertContentEquals(bytes.copyOfRange(0, 2 * 1024 * 1024), prefix)

        engine.ingest(fileId, 2L * 1024 * 1024, bytes.copyOfRange(2 * 1024 * 1024, total.toInt()))
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        assertEquals(listOf(fileId), world.readyFiles)
    }

    @Test
    fun engine_reportsProgressAndReadyOnItsOwnFlow() = runTest {
        val engine = startEngine()
        val total = 4L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        // A partial prefix commits and reports Progress; completion reports Ready alone (no
        // Progress immediately before it).
        engine.ingest(fileId, 0, bytes.copyOfRange(0, 2048))
        engine.checkpoint()
        engine.ingest(fileId, 2048, bytes.copyOfRange(2048, total.toInt()))
        engine.checkpoint()

        assertTrue(world.receiveEvents.first() is FileReceiveEvent.Progress, "events: ${world.receiveEvents}")
        assertEquals(listOf(FileReceiveEvent.Ready(fileId)), world.receiveEvents.filterIsInstance<FileReceiveEvent.Ready>())
        assertEquals(FileReceiveEvent.Ready(fileId), world.receiveEvents.last(), "no Progress before Ready: ${world.receiveEvents}")
    }

    @Test
    fun gapTrigger_stallsAnIdleReceive() = runTest {
        val engine = startEngine()
        val total = 4L * 1024
        val manifest = world.manifestFor(world.bytes(total.toInt()))
        val fileId = manifest.fileId
        engine.checkOffer(manifest)

        val later = world.clock.now() + 1.days
        assertTrue(engine.markStalled(fileId, now = later))
        assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
    }

    @Test
    fun gapTrigger_racingACompletion_leavesTheFileReady() = runTest {
        val engine = startEngine()
        val total = 4L * 1024
        val manifest = world.manifestFor(world.bytes(total.toInt()))
        val fileId = manifest.fileId
        engine.checkOffer(manifest)
        val sweptRow = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.IN_FLIGHT, sweptRow.status)
        engine.ingest(fileId, 0, world.bytes(total.toInt()))
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)

        val later = world.clock.now() + 1.days
        assertFalse(engine.markStalled(fileId, now = later))
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
    }

    @Test
    fun appendFailure_keepsTheReceive_andTheNextCheckpointCompletesIt() = runTest {
        files.writeBudget = 512
        val engine = startEngine()
        val total = 4L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        // The chunk is durable before the drain fails, so it is still ACKed.
        assertIs<FileIngestResult.Staged>(engine.ingest(fileId, 0, bytes))
        engine.checkpoint()
        val row = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.IN_FLIGHT, row.status, "an I/O error is not a verdict on the file")
        assertEquals(0L, row.contiguousBytes)
        assertTrue(world.failedFiles.isEmpty())
        assertTrue(world.receiveEvents.none { it is FileReceiveEvent.Failed })

        files.writeBudget = null
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        assertContentEquals(bytes, storedBytes(fileId))
    }

    @Test
    fun alreadyReady_answersCompleteAtOffer() = runTest {
        val engine = startEngine()
        val total = 1L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        engine.checkOffer(manifest)
        engine.ingest(fileId, 0, bytes)
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)

        assertIs<FileOfferVerdict.AlreadyReady>(
            engine.checkOffer(manifest),
        )
    }

    @Test
    fun straddlingMismatch_recovers() = runTest {
        val engine = startEngine()
        // Two blocks: 1 MiB each (total 2 MiB, block size 1 MiB).
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertEquals(1024 * 1024, manifest.blockSize)

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        // Stage a straddling range first: [blockSize-100, total) with a bad second block.
        val blockSize = manifest.blockSize
        val straddleStart = blockSize.toLong() - 100
        val straddling = bytes.copyOfRange(straddleStart.toInt(), total.toInt())
        // Tamper the block-1 part (everything from blockSize onward in this range).
        for (i in 100 until straddling.size) {
            straddling[i] = (straddling[i].toInt() xor 0xff).toByte()
        }
        engine.ingest(fileId, straddleStart, straddling)
        // Then the good first block.
        engine.ingest(fileId, 0, bytes.copyOfRange(0, blockSize))
        engine.checkpoint()

        val stalled = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.STALLED, stalled.status)
        assertEquals(blockSize.toLong(), stalled.contiguousBytes)
        // Earlier block kept on disk.
        val prefix = TestFiles.read(part(fileId)).copyOf(manifest.blockSize)
        assertContentEquals(bytes.copyOfRange(0, blockSize), prefix)

        engine.ingest(fileId, blockSize.toLong(), bytes.copyOfRange(blockSize, total.toInt()))
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
    }

    @Test
    fun retryLimit_holdsExactly() = runTest {
        world.config.value = OrchestratorConfig(fileHashRetryLimit = 3)
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.ingest(fileId, 0, bytes.copyOfRange(0, 1024 * 1024))
        repeat(2) {
            val bad = bytes.copyOfRange(1024 * 1024, total.toInt())
            bad[0] = (bad[0].toInt() xor 0xff).toByte()
            engine.ingest(fileId, 1024L * 1024, bad)
            engine.checkpoint()
            assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
        }
        val bad = bytes.copyOfRange(1024 * 1024, total.toInt())
        bad[0] = (bad[0].toInt() xor 0xff).toByte()
        engine.ingest(fileId, 1024L * 1024, bad)
        engine.checkpoint()
        assertEquals(FileReceiveStatus.FAILED, receives.find(fileId)?.status)
        assertEquals(3, receives.find(fileId)?.hashMismatches)
    }

    @Test
    fun concurrentIngestAndCheckpoint_completesOnce() = runTest {
        val engine = startEngine()
        val total = 10L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        kotlinx.coroutines.coroutineScope {
            val chunk = 256 * 1024
            var off = 0L
            val jobs = mutableListOf<Job>()
            while (off < total) {
                val start = off
                val end = minOf(off + chunk, total)
                jobs += launch { engine.ingest(fileId, start, bytes.copyOfRange(start.toInt(), end.toInt())) }
                if (off % (1024 * 1024) == 0L) jobs += launch { engine.checkpoint() }
                off = end
            }
            jobs.joinAll()
        }
        engine.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        assertEquals(listOf(fileId), world.readyFiles)
    }

    @Test
    fun twoConcurrentOffers_fitOnlyOneAtATime() = runTest {
        files.freeSpace = 1500L
        val engine = startEngine()
        val first = world.manifestFor(world.bytes(1000))
        // A different file of the same size.
        val second = world.manifestFor(world.bytes(1000, seed = 1))
        // Two concurrent OFFERs: only one fits in 1500 bytes; the other sees the reservation.
        val deferredA = async { engine.checkOffer(first) }
        val deferredB = async { engine.checkOffer(second) }
        val verdicts = listOf(deferredA.await(), deferredB.await())
        assertEquals(1, verdicts.filterIsInstance<FileOfferVerdict.Accept>().size, "exactly one fits")
        assertEquals(1, verdicts.filterIsInstance<FileOfferVerdict.Refuse>().size, "the other is refused")
        val refused = verdicts.filterIsInstance<FileOfferVerdict.Refuse>().single()
        assertEquals(FileRefusalReason.NO_SPACE, refused.reason)
    }

    @Test
    fun heldFile_answersAlreadyReady() = runTest {
        val engine = startEngine()
        val total = 1L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        // Import into the store first (held), without any receive row.
        val source = world.source("held.bin", bytes)
        world.store.importHeld(FileSource.LocalPath(source), "held.bin", null, keepCopy = true)

        assertIs<FileOfferVerdict.AlreadyReady>(engine.checkOffer(manifest))
        assertNull(receives.find(fileId), "held content needs no receive row")
    }

    @Test
    fun endedReceives_needNoRequest() = runTest {
        files.freeSpace = 10L
        val engine = startEngine()
        val total = 1000L
        val manifest = world.manifestFor(world.bytes(total.toInt()))
        val fileId = manifest.fileId
        val refused = engine.checkOffer(manifest)
        assertEquals(FileRefusalReason.NO_SPACE, assertIs<FileOfferVerdict.Refuse>(refused).reason)
        assertEquals(FileReceiveStatus.NO_SPACE, receives.find(fileId)?.status)
        assertNull(engine.heldCoverage(fileId), "a NO_SPACE file is not re-requested")
    }

    @Test
    fun decliningInflight_leavesNoPart() = runTest {
        val engine = startEngine()
        val total = 4L * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId

        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.ingest(fileId, 0, bytes.copyOfRange(0, 1024))
        engine.decline(fileId, world.clock.now())
        assertEquals(FileReceiveStatus.DECLINED, receives.find(fileId)?.status)
        assertNull(files.fileSize(part(fileId)), "declining an in-flight file drops its .part")
        assertTrue(receives.stagedRefsByFile(fileId).isEmpty())
        assertEquals(1, world.failedFiles.size)
    }

    // -- Fetch append ----------------------------------------------------------------

    @Test
    fun fetchAppend_writesNoStagedRows() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        var off = 0L
        while (off < total) {
            val end = minOf(off + 256 * 1024, total)
            val result = engine.append(fileId, off, bytes.copyOfRange(off.toInt(), end.toInt()))
            assertTrue(result is FileAppendResult.Appended || result is FileAppendResult.Ready, "got $result")
            off = end
            if (result is FileAppendResult.Ready) break
        }

        assertTrue(receives.stagedRefsByFile(fileId).isEmpty(), "a fetch never stages")
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        assertContentEquals(bytes, storedBytes(fileId))
    }

    @Test
    fun stop_halfReceivedFile_canBeDeleted() = runTest {
        val engine = startEngine()
        val bytes = world.bytes(1024 * 1024)
        val manifest = world.manifestFor(bytes)
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.append(manifest.fileId, 0, bytes.copyOfRange(0, 256 * 1024))

        engine.stop()

        // As a reset does; the hooked files refuse it while the engine has the file open.
        files.delete(part(manifest.fileId), mustExist = true)
    }

    @Test
    fun fetchAppend_checkpointsByBytesAndByTime() = runTest {
        // Interval long enough that only the byte threshold and the explicit checkpoint move P.
        world.config.value = OrchestratorConfig(
            fileCheckpointBytes = 1L * 1024 * 1024,
            fileCheckpointInterval = 1000.seconds,
        )
        val engine = startEngine()
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        // Below the byte threshold: durable in the `.part`, P unchanged.
        var r = engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        assertIs<FileAppendResult.Appended>(r)
        assertEquals(0L, r.committedBytes)
        assertEquals(0L, receives.find(fileId)?.contiguousBytes)
        assertEquals(256 * 1024L, files.fileSize(part(fileId)))

        // Past the threshold: P advances without any staged rows.
        r = engine.append(fileId, 256 * 1024, bytes.copyOfRange(256 * 1024, 1152 * 1024))
        assertIs<FileAppendResult.Appended>(r)
        assertEquals(1152 * 1024L, r.committedBytes)
        assertTrue(receives.stagedRefsByFile(fileId).isEmpty())

        // Time checkpoint: more bytes without reaching the threshold, then the timer moves P.
        r = engine.append(fileId, 1152 * 1024, bytes.copyOfRange(1152 * 1024, 1408 * 1024))
        assertIs<FileAppendResult.Appended>(r)
        assertEquals(1152 * 1024L, r.committedBytes, "below threshold P does not move")
        engine.checkpoint()
        assertEquals(1408 * 1024L, receives.find(fileId)?.contiguousBytes)
    }

    @Test
    fun fetchAppend_mismatchReportsTheBlock() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        // Corrupt the second block.
        val bad = bytes.copyOf()
        val blockSize = manifest.blockSize
        val secondStart = blockSize
        for (i in 0 until minOf(blockSize, bad.size - secondStart)) {
            bad[secondStart + i] = (bad[secondStart + i] + 1).toByte()
        }
        var off = 0L
        var mismatch: FileAppendResult.Mismatch? = null
        while (off < total && mismatch == null) {
            val end = minOf(off + 256 * 1024, total)
            when (val r = engine.append(fileId, off, bad.copyOfRange(off.toInt(), end.toInt()))) {
                is FileAppendResult.Mismatch -> mismatch = r
                is FileAppendResult.Ready -> error("corrupt bytes must not complete")
                is FileAppendResult.Appended -> off = end
                is FileAppendResult.NoSpace, is FileAppendResult.Ended, is FileAppendResult.Defer ->
                    error("unexpected $r")
            }
        }
        assertNotNull(mismatch, "a bad block reports mismatch")
        assertEquals(1, mismatch.blockIndex)
        // P rewinds to at most the bad block's start.
        assertTrue((receives.find(fileId)?.contiguousBytes ?: Long.MAX_VALUE) <= blockSize.toLong())
    }

    @Test
    fun fetchAppend_resumeFromPTruncatesUncommittedSuffix() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))

        // Two frames below the checkpoint: durable in the `.part`, P still 0.
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        engine.append(fileId, 256 * 1024, bytes.copyOfRange(256 * 1024, 512 * 1024))
        assertEquals(512 * 1024L, files.fileSize(part(fileId)))
        assertEquals(0L, receives.find(fileId)?.contiguousBytes)

        // A new fetch names P (0) while the `.part` still holds the old suffix: truncate and re-send.
        val r = engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        assertIs<FileAppendResult.Appended>(r)
        assertEquals(256 * 1024L, files.fileSize(part(fileId)))
        assertContentEquals(
            bytes.copyOfRange(0, 256 * 1024),
            TestFiles.read(part(fileId)),
        )
    }

    @Test
    fun fetchAppend_offsetMismatchThrows() = runTest {
        val engine = startEngine()
        val total = 1L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        // Neither the committed prefix (0, below the checkpoint) nor the uncommitted end (256 KiB).
        assertFailsWith<IllegalArgumentException> {
            engine.append(fileId, 1, bytes.copyOfRange(1, 1 + 256 * 1024))
        }
    }

    @Test
    fun fetchAppend_fsyncsOnlyAtCheckpoints() = runTest {
        world.config.value = OrchestratorConfig(fileCheckpointBytes = 1L * 1024 * 1024)
        val engine = startEngine()
        val total = 3L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        files.syncs = 0
        // 64 KiB frames: fifteen below the 1 MiB checkpoint, then the sixteenth reaches it.
        val frame = 64 * 1024
        repeat(15) { i ->
            assertIs<FileAppendResult.Appended>(
                engine.append(
                    fileId,
                    i.toLong() * frame,
                    bytes.copyOfRange(i * frame, (i + 1) * frame)
                )
            )
        }
        assertEquals(0, files.syncs, "no fsync between checkpoints")
        val r = engine.append(fileId, 15L * frame, bytes.copyOfRange(15 * frame, 16 * frame))
        assertEquals(1024 * 1024L, assertIs<FileAppendResult.Appended>(r).committedBytes)
        assertEquals(1, files.syncs, "one fsync for the checkpoint")
    }

    @Test
    fun fetchAppend_writeFailure_propagatesAndKeepsTheReceive() = runTest {
        files.writeError = "I/O error"
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        files.writeBudget = 100L * 1024
        assertFailsWith<IOException> {
            engine.append(fileId, 256 * 1024, bytes.copyOfRange(256 * 1024, 2 * 256 * 1024))
        }
        // Nothing is declined or deleted: the next fetch resumes from P.
        val row = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.IN_FLIGHT, row.status)
        assertEquals(0L, row.contiguousBytes)
        assertTrue(world.failedFiles.isEmpty())
        files.writeBudget = null
        var off = 0L
        while (off < total) {
            val end = minOf(off + 256 * 1024, total)
            engine.append(fileId, off, bytes.copyOfRange(off.toInt(), end.toInt()))
            off = end
        }
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        assertContentEquals(bytes, storedBytes(fileId))
    }

    @Test
    fun fetchAppend_diskFull_endsTheReceiveAsNoSpace() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        files.freeSpace = 1024
        assertIs<FileAppendResult.NoSpace>(
            engine.append(
                fileId,
                256 * 1024,
                bytes.copyOfRange(256 * 1024, 512 * 1024)
            )
        )
        assertEquals(FileReceiveStatus.NO_SPACE, receives.find(fileId)?.status)
        assertNull(files.fileSize(part(fileId)))
        assertEquals(listOf(fileId to FileCancelReason.NO_SPACE), world.failedFiles)
    }

    @Test
    fun fetchAppend_afterTheReceiveEnded_isEnded() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        engine.decline(fileId, world.clock.now())
        // A frame still in flight after the user's decline: an expected race, not an error.
        assertIs<FileAppendResult.Ended>(engine.append(fileId, 256 * 1024, bytes.copyOfRange(256 * 1024, 512 * 1024)))
    }

    @Test
    fun fetchWrite_resumesAStalledReceive() = runTest {
        val engine = startEngine()
        val total = 2L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        assertTrue(engine.markStalled(fileId, world.clock.now()))
        assertEquals(FileReceiveStatus.STALLED, receives.find(fileId)?.status)
        // A source resumes delivery: the gap trigger must watch this receive again.
        engine.append(fileId, 0, bytes.copyOfRange(0, 256 * 1024))
        assertEquals(FileReceiveStatus.IN_FLIGHT, receives.find(fileId)?.status)
    }

    @Test
    fun readyFileWhoseStoredCopyWasLost_isReceivedAgain() = runTest {
        val engine = startEngine()
        val total = 1L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        assertIs<FileAppendResult.Ready>(engine.append(fileId, 0, bytes))
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(fileId)?.status)
        // The stored copy rots: serving marks it SOURCE_LOST.
        descriptors.setStatus(fileId, FileDescriptorStatus.SOURCE_LOST)
        // A holder's OFFER is accepted again instead of being answered "already have it".
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        val row = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.IN_FLIGHT, row.status)
        assertEquals(0L, row.contiguousBytes)
        assertIs<FileAppendResult.Ready>(engine.append(fileId, 0, bytes))
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(fileId)?.status)
    }

    @Test
    fun orphanPartFiles_areDeletedAtRecovery_activeOnesKept() = runTest {
        val engine = startEngine()
        val total = 1L * 1024 * 1024
        val manifest = world.manifestFor(world.bytes(total.toInt()))
        val fileId = manifest.fileId
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        // A `.part` no receive refers to (a delete that failed before a crash).
        val orphan = Path(world.incomingDir, "${"ab".repeat(32)}.part")
        files.openAppendWriter(orphan, null).use { it.flushAndSync() }
        assertTrue(files.exists(orphan))

        engine.closeHandles()
        val restarted = startEngine()
        assertFalse(files.exists(orphan), "the orphan is deleted")
        assertTrue(files.exists(part(fileId)), "the active receive keeps its .part")
    }

    @Test
    fun fetchAppend_afterAdoptCrashBeforeReady_completesInsteadOfRewinding() = runTest {
        val total = 1L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        val engine = startEngine(fileStore = crashingAfterAdoption())
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        // The completion is ACKed, but it stopped after the adoption: HELD descriptor, P = total, no `.part`.
        assertIs<FileIngestResult.Staged>(engine.ingest(fileId, 0, bytes))
        val inFlight = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.IN_FLIGHT, inFlight.status)
        assertEquals(total, inFlight.contiguousBytes, "P was committed before the adoption")
        assertNull(files.fileSize(part(fileId)), "the .part was renamed into the store")
        assertEquals(FileDescriptorStatus.HELD, descriptors.findById(fileId)?.status)

        // A second transfer's fetch append arrives before any checkpoint: the store already holds the
        // file, so the append completes instead of rewinding P to 0 and re-fetching the whole file.
        val appended = engine.append(fileId, total - 4096, bytes.copyOfRange(bytes.size - 4096, bytes.size))

        assertIs<FileAppendResult.Ready>(appended, "an already-adopted receive must not rewind")
        val ready = assertNotNull(receives.find(fileId))
        assertEquals(FileReceiveStatus.READY, ready.status)
        assertEquals(total, ready.contiguousBytes)
        assertNull(files.fileSize(part(fileId)), "no .part is recreated")
        assertEquals(listOf(fileId), world.readyFiles)
        val descriptor = assertNotNull(descriptors.findById(fileId))
        assertEquals(FileDescriptorStatus.HELD, descriptor.status)
        assertContentEquals(
            bytes,
            TestFiles.read((descriptor.source as FileSource.LocalPath).path),
        )
    }

    @Test
    fun fetchCompletion_crashBetweenCommitAndRename_finishesWithoutRefetching() = runTest {
        val total = 1L * 1024 * 1024
        val bytes = world.bytes(total.toInt())
        val manifest = world.manifestFor(bytes)
        val fileId = manifest.fileId
        files.onMove = { _, _ -> throw InjectedCrash("move") }
        val engine = startEngine()
        assertIs<FileOfferVerdict.Accept>(engine.checkOffer(manifest))
        assertFailsWith<InjectedCrash> { engine.append(fileId, 0, bytes) }
        // P was committed before the rename: the restart has nothing left to fetch.
        assertEquals(total, receives.find(fileId)?.contiguousBytes)

        engine.closeHandles()
        files.onMove = { _, _ -> }
        val restarted = startEngine()
        restarted.checkpoint()
        assertEquals(FileReceiveStatus.READY, receives.find(fileId)?.status)
        val descriptor = assertNotNull(descriptors.findById(fileId))
        assertContentEquals(bytes, TestFiles.read((descriptor.source as FileSource.LocalPath).path))
    }
}
