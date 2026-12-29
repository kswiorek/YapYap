package org.yapyap.orchestrator.file.receive

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.file.FileCoverageReader
import org.yapyap.orchestrator.file.FileDescriptorReader
import org.yapyap.orchestrator.file.FileDescriptorStatus
import org.yapyap.orchestrator.file.FileIds
import org.yapyap.orchestrator.file.FileReceiveControl
import org.yapyap.orchestrator.file.FileReceiveEvent
import org.yapyap.orchestrator.file.FileReceiveRow
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileReceiveStore
import org.yapyap.orchestrator.file.FileStore
import org.yapyap.orchestrator.file.PendingFilePullReader
import org.yapyap.orchestrator.file.StagedRange
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.protocol.FileId
import org.yapyap.protocol.envelopes.FileCancelReason
import org.yapyap.protocol.envelopes.FileManifest
import org.yapyap.protocol.envelopes.FileRequest
import org.yapyap.routing.file.port.FileAppendResult
import org.yapyap.routing.file.port.FileCoverage
import org.yapyap.routing.file.port.FileIngestPort
import org.yapyap.routing.file.port.FileIngestResult
import org.yapyap.routing.file.port.FileOfferVerdict
import org.yapyap.routing.file.port.FileRefusalReason
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Instant

private sealed interface DrainOutcome {
    data object NothingDrainable : DrainOutcome
    data class Advanced(val newP: Long) : DrainOutcome
    data object Completed : DrainOutcome
    data class Mismatched(val blockIndex: Int, val blockStart: Long) : DrainOutcome
    data class Failed(val blockIndex: Int) : DrainOutcome
    data object NoSpace : DrainOutcome
    data object Ended : DrainOutcome
}

private val ACTIVE = setOf(FileReceiveStatus.IN_FLIGHT, FileReceiveStatus.STALLED)

private val TERMINAL = setOf(
    FileReceiveStatus.FAILED,
    FileReceiveStatus.DECLINED,
    FileReceiveStatus.NO_SPACE,
)

/**
 * The receive engine (design §8): one engine for both classes. The small/large distinction is
 * send-side path policy; the receiver never branches on it.
 *
 * - Byte coverage is the whole model. Chunks from any number of transfers, with any chunkings,
 *   land their byte ranges; fully covered ranges are duplicates and are dropped.
 * - Durable before ACK, checkpointed. Staged ranges are recorded in one DB transaction before
 *   the chunk is ACKed. P advances only at checkpoints (when `fileCheckpointBytes` are drainable,
 *   every `fileCheckpointInterval`, and at completion): append what is drainable, fsync the
 *   `.part` once, verify the completed blocks from disk, then advance P and drop the drained
 *   staged rows in one DB transaction.
 * - P is never committed past an unverified block. A mismatch truncates to the block's start
 *   and CANCELs the live transfers.
 *
 * Every verb runs under its file's lock; only the free-space reservation takes a global one.
 * Events are sent after the lock is released.
 */
internal class ReceiveEngine(
    private val receives: FileReceiveStore,
    private val descriptors: FileDescriptorReader,
    private val pullRows: PendingFilePullReader,
    private val crypto: CryptoProvider,
    private val files: FileAccess,
    private val paths: ReceivePaths,
    private val config: StateFlow<OrchestratorConfig>,
    private val fileStore: FileStore,
    private val clock: Clock = Clock.System,
) : FileIngestPort, FileCoverageReader, FileReceiveControl {
    private val writer = PartWriter(files, crypto)

    private val events = MutableSharedFlow<FileReceiveEvent>(extraBufferCapacity = 64)

    /** Progress, readiness and failures of the files this engine receives. */
    val receiveEvents: Flow<FileReceiveEvent> = events.asSharedFlow()

    private val locksGuard = Mutex()
    private val locks = mutableMapOf<FileId, FileLock>()
    private val spaceMutex = Mutex()

    @Volatile
    private var recovered = false

    private var job: Job? = null

    /** Recovers, then checkpoints on the timer. Ingest answers `Defer` until recovery succeeds. */
    fun start(scope: CoroutineScope) {
        check(job == null) { "ReceiveEngine already started" }
        job = scope.launch {
            while (!recovered) {
                val done = guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "Receive recovery failed; retrying",
                ) { recover(clock.now()) }
                if (done == null) delay(config.value.fileCheckpointInterval)
            }
            while (true) {
                delay(config.value.fileCheckpointInterval)
                guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "Checkpoint sweep failed; will retry",
                ) { checkpoint() }
            }
        }
    }

    /** Ends the checkpoints and closes the `.part` files, which a reset could not delete on Windows otherwise. */
    suspend fun stop() {
        job?.cancelAndJoin()
        job = null
        closeHandles()
    }

    /**
     * Closes every cached `.part` handle, as process death would. A test that simulates a crash
     * between two engine instances calls this before the restarted engine touches the files.
     */
    internal suspend fun closeHandles() = writer.closeAll()

    /** Runs recovery inline, for tests that do not call [start]. */
    internal suspend fun recoverNow(now: Instant = clock.now()) = recover(now)

    // -- FileIngestPort -----------------------------------------------------------

    /** A store or disk failure while checking is transient: the sender retries the OFFER. */
    override suspend fun checkOffer(offer: FileManifest): FileOfferVerdict {
        if (!recovered) return FileOfferVerdict.Defer
        return guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "OFFER check failed; deferring",
            mapOf("fileId" to offer.fileId),
        ) { offerVerdict(offer) } ?: FileOfferVerdict.Defer
    }

    /** A store or disk failure before the chunk is staged is transient: the sender resends it. */
    override suspend fun ingest(
        fileId: FileId,
        byteOffset: Long,
        plaintext: ByteArray,
    ): FileIngestResult {
        if (!recovered) return FileIngestResult.Defer
        return guarded(
            LogComponent.FILE,
            LogEvent.FILE_CHUNK_DEFERRED,
            "File chunk deferred: staging failed",
            mapOf("fileId" to fileId),
        ) { ingestChunk(fileId, byteOffset, plaintext) } ?: FileIngestResult.Defer
    }

    /**
     * Fetch append (design §6.6, §8). Only a not-yet-recovered engine defers; a failed write,
     * fsync or verify propagates, leaving P where it was, and the fetch resumes from P.
     */
    override suspend fun append(fileId: FileId, offset: Long, bytes: ByteArray): FileAppendResult {
        if (!recovered) return FileAppendResult.Defer
        return appendBytes(fileId, offset, bytes)
    }

    /**
     * Durable held coverage for building a REQUEST (design §3.2, §9): the contiguous prefix plus
     * the capped missing ranges beyond it. Null when the file needs no request: held, DELETED,
     * READY, or ended (FAILED, DECLINED and NO_SPACE wait for the user to re-open them).
     */
    override suspend fun heldCoverage(fileId: FileId): FileCoverage? {
        when (descriptors.findById(fileId)?.status) {
            FileDescriptorStatus.HELD, FileDescriptorStatus.DELETED -> return null
            FileDescriptorStatus.SOURCE_LOST, null -> Unit
        }
        return withFile(fileId) { _ ->
            val row =
                receives.find(fileId)?.let { forgetLostReady(it) } ?: return@withFile FileCoverage(0L, emptyList())
            if (row.status !in ACTIVE) return@withFile null
            Coverage.heldCoverage(
                row.contiguousBytes,
                receives.stagedRefsByFile(fileId),
                FileRequest.MAX_MISSING_RANGES,
                row.manifest.totalBytes,
            )
        }
    }

    // -- FileReceiveControl ---------------------------------------------------------

    override suspend fun markStalled(fileId: FileId, now: Instant): Boolean = withFile(fileId) { _ ->
        val row = receives.find(fileId) ?: return@withFile false
        if (row.status != FileReceiveStatus.IN_FLIGHT) return@withFile false
        receives.updateStatus(fileId, FileReceiveStatus.STALLED, now)
        true
    }

    override suspend fun decline(fileId: FileId, now: Instant) {
        withFile(fileId) { out ->
            val row = receives.find(fileId) ?: return@withFile
            if (row.status != FileReceiveStatus.READY) declineRow(row, FileReceiveStatus.DECLINED, now, out)
        }
    }

    override suspend fun reopen(fileId: FileId): Boolean = withFile(fileId) { _ ->
        val row = receives.find(fileId)?.let { forgetLostReady(it) } ?: return@withFile true
        when (row.status) {
            FileReceiveStatus.READY,
            FileReceiveStatus.IN_FLIGHT,
            FileReceiveStatus.STALLED,
                -> false

            else -> {
                receives.deleteWithStaged(fileId)
                true
            }
        }
    }

    override suspend fun markFileDeleted(fileId: FileId) {
        withFile(fileId) { _ -> fileStore.markDeleted(fileId) }
    }

    override suspend fun deleteReceived(fileId: FileId) {
        withFile(fileId) { _ ->
            // The `.part` is the engine's; the store keeps the descriptor (a DELETED marker).
            writer.close(paths.part(fileId))
            files.delete(paths.part(fileId))
            receives.deleteWithStaged(fileId)
        }
    }

    // -- Checkpoints and restart -----------------------------------------------------

    /** Drains every active receive. A failing file is logged and retried on the next pass. */
    suspend fun checkpoint(now: Instant = clock.now()) {
        if (!recovered) return
        for (listed in receives.active()) {
            guarded(
                LogComponent.FILE,
                LogEvent.FILE_TASK_FAILED,
                "Checkpoint failed; will retry",
                mapOf("fileId" to listed.manifest.fileId),
            ) {
                withFile(listed.manifest.fileId) { out ->
                    val row = receives.find(listed.manifest.fileId) ?: return@withFile
                    if (row.status !in ACTIVE) return@withFile
                    if (row.contiguousBytes >= row.manifest.totalBytes) {
                        completeRow(row, now, out)
                    } else if (receives.stagedBytes(row.manifest.fileId) > 0) {
                        drainRow(row, now, out)
                    } else {
                        // No staged rows: a fetch file whose `.part` grew past P.
                        commitFetchPrefix(row, out)
                    }
                }
            }
        }
    }

    /**
     * Restart repair, under each file's lock, before ingest accepts calls:
     * - an active `.part` longer than P is truncated to P; a shorter one rewinds P to what
     *   survived; a missing one is recreated and P rewinds to 0. Staged rows are kept (ACKed,
     *   durable) and drain once the prefix is back;
     * - a DELETED descriptor drops any receive row, `.part` and staged rows a failed delete left,
     *   and the store retries the copy-bytes deletion;
     * - an ended receive drops any `.part` and staged rows a failed cleanup left;
     * - a READY row whose descriptor is missing (crash between READY and adopt) is re-adopted;
     * - a store-dir copy no descriptor references (a crash between an import's move and its row)
     *   is deleted, after every adoption above has run.
     */
    private suspend fun recover(now: Instant) {
        for (deleted in descriptors.deleted()) {
            withFile(deleted.manifest.fileId) { _ ->
                // A download click may have re-held or removed the marker since the query.
                if (descriptors.findById(deleted.manifest.fileId)?.status != FileDescriptorStatus.DELETED) {
                    return@withFile
                }
                writer.close(paths.part(deleted.manifest.fileId))
                files.delete(paths.part(deleted.manifest.fileId))
                receives.deleteWithStaged(deleted.manifest.fileId)
                fileStore.markDeleted(deleted.manifest.fileId)
            }
        }
        for (listed in receives.active()) {
            withFile(listed.manifest.fileId) { _ ->
                val row = receives.find(listed.manifest.fileId) ?: return@withFile
                if (row.status in ACTIVE) recoverPart(row, now)
            }
        }
        for (listed in receives.all().filter { it.status in TERMINAL }) {
            withFile(listed.manifest.fileId) { _ ->
                val part = paths.part(listed.manifest.fileId)
                writer.close(part)
                if (files.exists(part)) files.delete(part)
                if (receives.stagedBytes(listed.manifest.fileId) > 0) receives.deleteStagedByFile(listed.manifest.fileId)
            }
        }
        deleteOrphanParts()
        for (listed in receives.ready()) {
            withFile(listed.manifest.fileId) { out ->
                if (descriptors.findById(listed.manifest.fileId) == null) {
                    writer.close(paths.part(listed.manifest.fileId))
                    fileStore.adoptReceived(paths.part(listed.manifest.fileId), listed.manifest)
                }
                out += FileReceiveEvent.Ready(listed.manifest.fileId)
            }
        }
        fileStore.deleteOrphanCopies()
        recovered = true
    }

    /**
     * `.part` files with no active receive (a delete that failed, or a crash between a row's end
     * and its file's delete): nothing refers to them, so they would hold space forever. Only the
     * engine writes `incoming/`, so this never races a receive.
     */
    private suspend fun deleteOrphanParts() {
        val active = receives.active().map { it.manifest.fileId.value }.toSet()
        for (name in files.listFileNames(paths.incomingDir)) {
            if (!name.endsWith(PART_SUFFIX)) continue
            if (name.removeSuffix(PART_SUFFIX) in active) continue
            files.delete(Path(paths.incomingDir.toString(), name))
        }
    }

    private suspend fun recoverPart(row: FileReceiveRow, now: Instant) {
        // Crash after the READY rename: the final file holds every byte; adopting is idempotent and
        // the checkpoint then completes the row.
        if (row.contiguousBytes >= row.manifest.totalBytes) {
            writer.close(paths.part(row.manifest.fileId))
            if (fileStore.adoptReceived(paths.part(row.manifest.fileId), row.manifest)) return
        }
        val part = paths.part(row.manifest.fileId)
        val size = files.fileSize(part)
        when {
            size == null -> {
                AppLog.warn(
                    component = LogComponent.FILE,
                    event = LogEvent.FILE_TASK_FAILED,
                    message = "Receive .part missing at restart; re-fetching its prefix",
                    fields = mapOf("fileId" to row.manifest.fileId),
                )
                createEmptyPart(row, now)
            }

            size > row.contiguousBytes -> writer.truncateTo(part, row.contiguousBytes)
            size < row.contiguousBytes -> receives.updateProgress(
                row.manifest.fileId, size, row.hashMismatches, FileReceiveStatus.IN_FLIGHT, now,
            )
        }
    }

    // -- Verbs' bodies ---------------------------------------------------------------

    private suspend fun offerVerdict(offer: FileManifest): FileOfferVerdict {
        when (descriptors.findById(offer.fileId)?.status) {
            FileDescriptorStatus.DELETED -> return FileOfferVerdict.Refuse(FileRefusalReason.NOT_RETRYABLE)
            FileDescriptorStatus.HELD -> return FileOfferVerdict.AlreadyReady
            FileDescriptorStatus.SOURCE_LOST, null -> Unit
        }
        return withFile(offer.fileId) { _ ->
            // READY with no HELD descriptor (checked above): the stored bytes were lost
            // (SOURCE_LOST), so the receive starts over.
            val existing = receives.find(offer.fileId)?.let { forgetLostReady(it) }
            val validBlockList = FileIds.checkBlockList(
                crypto, offer.fileId, offer.totalBytes, offer.blockSize, offer.blockHashes,
            )
            when {
                existing != null && existing.status in TERMINAL ->
                    FileOfferVerdict.Refuse(FileRefusalReason.NOT_RETRYABLE)

                existing == null && !validBlockList ->
                    FileOfferVerdict.Refuse(FileRefusalReason.INVALID_OFFER)

                existing == null && pullRows.find(offer.fileId) == null -> {
                    // Unlike sync, an early OFFER is refused, not kept: the pull row created a
                    // moment later asks again, and the holder serves a fresh seal.
                    AppLog.info(
                        component = LogComponent.FILE,
                        event = LogEvent.FILE_OFFER_UNWANTED,
                        message = "File OFFER refused: no pull row",
                        fields = mapOf("fileId" to offer.fileId),
                    )
                    FileOfferVerdict.Refuse(FileRefusalReason.NOT_RETRYABLE)
                }

                existing == null -> spaceMutex.withLock { reserve(offer) }

                existing.manifest.totalBytes != offer.totalBytes || !validBlockList ->
                    FileOfferVerdict.Refuse(FileRefusalReason.INVALID_OFFER)

                else -> {
                    val adopted = if (existing.contiguousBytes >= existing.manifest.totalBytes) {
                        writer.close(paths.part(offer.fileId))
                        fileStore.adoptReceived(paths.part(offer.fileId), existing.manifest)
                    } else {
                        false
                    }
                    if (!adopted && !files.exists(paths.part(offer.fileId))) {
                        createEmptyPart(existing, clock.now())
                    }
                    FileOfferVerdict.Accept
                }
            }
        }
    }

    /**
     * Free-space reservation (design §14): the OFFER fits only if free space minus the
     * outstanding `total − P` of every active receive holds it. Runs under the reservation
     * mutex, so two OFFERs never both claim the same space. No space is NO_SPACE, so the
     * message trigger stops re-requesting; it is never retried automatically.
     */
    private suspend fun reserve(offer: FileManifest): FileOfferVerdict {
        val now = clock.now()
        val reserved = receives.active()
            .sumOf { maxOf(0L, it.manifest.totalBytes - it.contiguousBytes) }
        files.createDirectories(paths.incomingDir)
        if (files.freeSpaceBytes(paths.incomingDir) - reserved < offer.totalBytes) {
            receives.upsert(offeredRow(offer, FileReceiveStatus.NO_SPACE, now))
            AppLog.info(
                component = LogComponent.FILE,
                event = LogEvent.FILE_RECEIVE_FAILED,
                message = "File OFFER declined: no space",
                fields = mapOf("fileId" to offer.fileId, "totalBytes" to offer.totalBytes),
            )
            return FileOfferVerdict.Refuse(FileRefusalReason.NO_SPACE)
        }
        files.openAppendWriter(paths.part(offer.fileId), null).use { it.flushAndSync() }
        receives.upsert(offeredRow(offer, FileReceiveStatus.IN_FLIGHT, now))
        AppLog.info(
            component = LogComponent.FILE,
            event = LogEvent.FILE_OFFER_ACCEPTED,
            message = "File OFFER accepted",
            fields = mapOf("fileId" to offer.fileId),
        )
        return FileOfferVerdict.Accept
    }

    private suspend fun ingestChunk(
        fileId: FileId,
        byteOffset: Long,
        plaintext: ByteArray,
    ): FileIngestResult = withFile(fileId) { out ->
        val now = clock.now()
        val row = receives.find(fileId) ?: return@withFile FileIngestResult.Refused
        val p = row.contiguousBytes
        val total = row.manifest.totalBytes
        when (row.status) {
            FileReceiveStatus.READY -> return@withFile FileIngestResult.Duplicate(p, total)
            in TERMINAL -> return@withFile FileIngestResult.Refused
            else -> Unit
        }
        if (plaintext.isEmpty()) return@withFile FileIngestResult.Duplicate(p, total)
        if (byteOffset < 0 || (total > 0 && byteOffset >= total)) return@withFile FileIngestResult.Refused
        if (total == 0L) {
            if (!completeRow(row, now, out)) return@withFile FileIngestResult.Refused
            return@withFile FileIngestResult.Ready(0L, 0L)
        }
        val end = minOf(byteOffset + plaintext.size, total)
        if (end <= p) return@withFile FileIngestResult.Duplicate(p, total)
        val staged = receives.stagedRefsByFile(fileId)
        val uncovered = Coverage.uncovered(byteOffset, end, p, staged)
        if (uncovered.isEmpty()) return@withFile FileIngestResult.Duplicate(p, total)
        val toStage = uncovered.map { (off, len) ->
            val srcOff = (off - byteOffset).toInt()
            StagedRange(off, len, plaintext.copyOfRange(srcOff, srcOff + len.toInt()))
        }
        val added = toStage.map { StagedSpan(it.startOffset, it.length) }
        // Chunks that extend the prefix are never held back by the bound (they drain at the next
        // checkpoint), but a drain that keeps failing would let them stage without limit: past
        // one more checkpoint's worth they wait too.
        val stagedAfter = staged.sumOf { it.length } + added.sumOf { it.length }
        val bound = if (Coverage.extendsPrefix(p, staged, added)) {
            config.value.maxStagedBytes + config.value.fileCheckpointBytes
        } else {
            config.value.maxStagedBytes
        }
        if (stagedAfter > bound) {
            AppLog.debug(
                component = LogComponent.FILE,
                event = LogEvent.FILE_CHUNK_DEFERRED,
                message = "File chunk deferred: staging bound",
                fields = mapOf("fileId" to fileId),
            )
            return@withFile FileIngestResult.Defer
        }
        receives.stageChunks(fileId, toStage, FileReceiveStatus.IN_FLIGHT, now)
        val drainable = Coverage.drainPlan(p, staged + added).newP
        if (drainable < total && drainable - p < config.value.fileCheckpointBytes) {
            return@withFile FileIngestResult.Staged(p, total)
        }
        // Completion or the byte threshold: drain now. The chunk is already durable, so a
        // failed drain still answers Staged and the checkpoint timer retries the drain.
        val outcome = guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "Drain after staging failed; the checkpoint timer retries",
            mapOf("fileId" to fileId),
        ) {
            drainRow(row.copy(status = FileReceiveStatus.IN_FLIGHT), now, out)
        } ?: return@withFile FileIngestResult.Staged(p, total)
        when (outcome) {
            DrainOutcome.NothingDrainable -> FileIngestResult.Staged(p, total)
            is DrainOutcome.Advanced -> FileIngestResult.Staged(outcome.newP, total)
            DrainOutcome.Completed -> FileIngestResult.Ready(total, total)
            is DrainOutcome.Mismatched -> FileIngestResult.Staged(outcome.blockStart, total)
            is DrainOutcome.Failed, DrainOutcome.NoSpace, DrainOutcome.Ended -> FileIngestResult.Refused
        }
    }

    /**
     * Ends [row] as [status] (DECLINED or NO_SPACE). The status is written first: a failure in the
     * cleanup below leaves leftovers recovery drops. Caller holds the lock.
     */
    private suspend fun declineRow(
        row: FileReceiveRow,
        status: FileReceiveStatus,
        now: Instant,
        out: MutableList<FileReceiveEvent>,
    ) {
        receives.updateStatus(row.manifest.fileId, status, now)
        receives.deleteStagedByFile(row.manifest.fileId)
        writer.close(paths.part(row.manifest.fileId))
        files.delete(paths.part(row.manifest.fileId))
        if (row.status in ACTIVE) {
            val reason =
                if (status == FileReceiveStatus.NO_SPACE) FileCancelReason.NO_SPACE else FileCancelReason.DECLINED
            out += FileReceiveEvent.Failed(row.manifest.fileId, reason)
        }
    }

    /**
     * Fetch append body: writes [bytes] at [offset] into the `.part` without staging or an fsync.
     * A checkpoint (a full `fileCheckpointBytes` past P, or the file's end) fsyncs, verifies the
     * blocks it completes and commits P. Time checkpoints run in [checkpoint].
     */
    private suspend fun appendBytes(fileId: FileId, offset: Long, bytes: ByteArray): FileAppendResult =
        withFile(fileId) { out ->
            require(offset >= 0) { "offset must be >= 0 but was $offset" }
            val now = clock.now()
            val row = receives.find(fileId) ?: return@withFile FileAppendResult.Ended
            when (row.status) {
                FileReceiveStatus.READY -> return@withFile FileAppendResult.Ready
                !in ACTIVE -> return@withFile FileAppendResult.Ended
                else -> Unit
            }
            val total = row.manifest.totalBytes
            if (total == 0L) {
                require(offset == 0L) { "fetch offset $offset != uncommitted end 0" }
                if (!completeRow(row, now, out)) return@withFile FileAppendResult.Ended
                return@withFile FileAppendResult.Ready
            }
            val part = paths.part(fileId)
            val size = files.fileSize(part) ?: run {
                // A completed receive whose `.part` is gone is already in the store: a crash between
                // `adoptReceived` and `markReady` leaves exactly this state. Completing is idempotent;
                // rewinding P here would wedge a HELD file as "receiving 0%".
                if (row.contiguousBytes >= row.manifest.totalBytes) {
                    writer.close(part)
                    if (fileStore.adoptReceived(part, row.manifest)) {
                        finishReady(row, now, out)
                        return@withFile FileAppendResult.Ready
                    }
                }
                createEmptyPart(row, now)
                0L
            }
            // A resume after a drop without a restart: the `.part` still holds the previous fetch's
            // unverified suffix past P. The write below truncates it.
            require(offset == size || (offset == row.contiguousBytes && size > offset)) {
                "fetch offset $offset != uncommitted end $size"
            }
            if (bytes.isEmpty()) return@withFile FileAppendResult.Appended(row.contiguousBytes)
            val end = offset + bytes.size
            require(end <= total) { "fetch bytes [$offset, $end) exceed total $total" }
            if (!declineIfNoSpace(row, bytes.size.toLong(), now, out)) return@withFile FileAppendResult.NoSpace
            writer.appendAt(part, offset, bytes, sync = false)
            // A source resumed delivery (design §14: STALLED → IN_FLIGHT), so the gap trigger
            // watches this receive again.
            val activeRow = if (row.status == FileReceiveStatus.STALLED) {
                receives.updateStatus(fileId, FileReceiveStatus.IN_FLIGHT, now)
                row.copy(status = FileReceiveStatus.IN_FLIGHT)
            } else {
                row
            }
            if (end < total && end - row.contiguousBytes < config.value.fileCheckpointBytes) {
                return@withFile FileAppendResult.Appended(row.contiguousBytes)
            }
            when (val outcome = commitPrefix(activeRow, end, out)) {
                DrainOutcome.NothingDrainable -> FileAppendResult.Appended(row.contiguousBytes)
                is DrainOutcome.Advanced -> FileAppendResult.Appended(outcome.newP)
                DrainOutcome.Completed -> FileAppendResult.Ready
                is DrainOutcome.Mismatched -> FileAppendResult.Mismatch(outcome.blockIndex)
                is DrainOutcome.Failed -> FileAppendResult.Mismatch(outcome.blockIndex)
                DrainOutcome.NoSpace -> FileAppendResult.NoSpace
                DrainOutcome.Ended -> FileAppendResult.Ended
            }
        }

    /**
     * Time checkpoint for a fetch file: fsyncs and commits the `.part` suffix past P that byte
     * checkpoints have not moved yet. Caller holds the file lock.
     */
    private suspend fun commitFetchPrefix(row: FileReceiveRow, out: MutableList<FileReceiveEvent>) {
        val size = files.fileSize(paths.part(row.manifest.fileId)) ?: return
        if (size <= row.contiguousBytes) return
        val newP = minOf(size, row.manifest.totalBytes)
        commitPrefix(row.copy(status = FileReceiveStatus.IN_FLIGHT), newP, out)
    }

    /**
     * Drains the contiguous run from P: append it, then let [commitPrefix] verify and commit it.
     * Caller holds the file lock.
     */
    private suspend fun drainRow(row: FileReceiveRow, now: Instant, out: MutableList<FileReceiveEvent>): DrainOutcome {
        val p = row.contiguousBytes
        val plan = Coverage.drainPlan(p, receives.stagedRefsByFile(row.manifest.fileId))
        if (plan.newP == p) return DrainOutcome.NothingDrainable
        val staged = receives.stagedOverlapping(row.manifest.fileId, p, plan.newP)
        val bytes = ByteArray((plan.newP - p).toInt())
        var cursor = p
        for (range in staged) {
            check(range.startOffset <= cursor) { "staged rows changed under the file lock" }
            val skip = (cursor - range.startOffset).toInt()
            val take = minOf(range.plaintext.size - skip, (plan.newP - cursor).toInt())
            if (take <= 0) continue
            range.plaintext.copyInto(bytes, (cursor - p).toInt(), skip, skip + take)
            cursor += take
        }
        check(cursor == plan.newP) { "staged rows do not cover the drain plan" }

        // The OFFER's reservation counted this file, but the disk can still fill from elsewhere:
        // a drain that cannot fit ends the receive as no space, like the fetch path, instead of
        // failing on every checkpoint while chunks keep arriving.
        if (!declineIfNoSpace(row, bytes.size.toLong(), now, out)) return DrainOutcome.NoSpace
        writer.appendAt(paths.part(row.manifest.fileId), p, bytes, sync = false)
        return commitPrefix(row, plan.newP, out)
    }

    /**
     * The shared tail of a fetch append or a drain: fsync the `.part`, verify every completed
     * block, then commit P and complete, or commit P and its staged cleanup. Caller holds the file
     * lock.
     */
    private suspend fun commitPrefix(
        row: FileReceiveRow,
        newP: Long,
        out: MutableList<FileReceiveEvent>,
    ): DrainOutcome {
        val blockSize = row.manifest.blockSize
        val blockHashes = row.manifest.blockHashes
        val now = clock.now()
        val part = paths.part(row.manifest.fileId)
        writer.sync(part)
        val bad = firstBadBlock(part, row, newP, blockSize, blockHashes)
        if (bad != null) return mismatch(row, bad, blockSize, now, out)
        if (newP >= row.manifest.totalBytes) {
            // P first, then the rename: a crash in between finds P = total and the checkpoint
            // finishes the rename, instead of finding P short with no `.part` and re-fetching.
            receives.updateProgress(row.manifest.fileId, newP, row.hashMismatches, row.status, now)
            return if (completeRow(row.copy(contiguousBytes = newP), now, out)) {
                DrainOutcome.Completed
            } else {
                DrainOutcome.Ended
            }
        }
        // commitDrain moves P and drops the staged rows below it in one transaction.
        receives.commitDrain(row.manifest.fileId, newP, row.hashMismatches, row.status, now)
        out += FileReceiveEvent.Progress(row.manifest.fileId, newP, row.manifest.totalBytes)
        return DrainOutcome.Advanced(newP)
    }

    /**
     * The OFFER's reservation counted this file, but the disk can still fill from elsewhere. A
     * receive that no longer fits is NO_SPACE (never retried automatically); false tells the
     * caller to end with its no-space result.
     */
    private suspend fun declineIfNoSpace(
        row: FileReceiveRow,
        bytes: Long,
        now: Instant,
        out: MutableList<FileReceiveEvent>,
    ): Boolean {
        if (files.freeSpaceBytes(paths.incomingDir) >= bytes) return true
        declineRow(row, FileReceiveStatus.NO_SPACE, now, out)
        AppLog.info(
            component = LogComponent.FILE,
            event = LogEvent.FILE_RECEIVE_FAILED,
            message = "File receive declined: no space",
            fields = mapOf("fileId" to row.manifest.fileId),
        )
        return false
    }

    /** The first block from the one holding P that [newP] completes and that fails its hash. */
    private suspend fun firstBadBlock(
        part: Path,
        row: FileReceiveRow,
        newP: Long,
        blockSize: Int,
        blockHashes: List<ByteArray>,
    ): Int? {
        val first = (row.contiguousBytes / blockSize).toInt()
        val lastComplete = if (newP >= row.manifest.totalBytes) {
            ((row.manifest.totalBytes - 1) / blockSize).toInt()
        } else {
            (newP / blockSize).toInt() - 1
        }
        return when (
            val check = writer.verifyBlocks(
                part, first, lastComplete, blockSize, row.manifest.totalBytes, blockHashes,
            )
        ) {
            BlockCheck.Verified -> null
            is BlockCheck.Mismatch -> check.blockIndex
        }
    }

    /**
     * A block failed its hash (design §8): truncate to its start, drop every
     * staged row and rewind P in one transaction, CANCEL the live transfers. STALLED
     * re-requests it; FAILED at `fileHashRetryLimit` mismatches.
     */
    private suspend fun mismatch(
        row: FileReceiveRow,
        blockIndex: Int,
        blockSize: Int,
        now: Instant,
        out: MutableList<FileReceiveEvent>,
    ): DrainOutcome {
        val blockStart = blockIndex.toLong() * blockSize
        // Truncate before the commit: if it fails nothing is committed and the next drain redoes it.
        writer.truncateTo(paths.part(row.manifest.fileId), blockStart)
        val mismatches = row.hashMismatches + 1
        val failed = mismatches >= config.value.fileHashRetryLimit
        val status = if (failed) FileReceiveStatus.FAILED else FileReceiveStatus.STALLED
        receives.commitMismatch(row.manifest.fileId, blockStart, mismatches, status, now)
        AppLog.warn(
            component = LogComponent.FILE,
            event = LogEvent.FILE_BLOCK_MISMATCH,
            message = "File block failed its hash",
            fields = mapOf("fileId" to row.manifest.fileId, "block" to blockIndex, "mismatches" to mismatches),
        )
        if (!failed) return DrainOutcome.Mismatched(blockIndex, blockStart)
        writer.close(paths.part(row.manifest.fileId))
        files.delete(paths.part(row.manifest.fileId))
        out += FileReceiveEvent.Failed(row.manifest.fileId, FileCancelReason.ABORT)
        AppLog.info(
            component = LogComponent.FILE,
            event = LogEvent.FILE_RECEIVE_FAILED,
            message = "File receive failed: hash retry limit",
            fields = mapOf("fileId" to row.manifest.fileId),
        )
        return DrainOutcome.Failed(blockIndex)
    }

    /**
     * Completes a receive at P = total: the store adopts the `.part` (rename, directory fsync,
     * descriptor), then the row goes READY. Both steps are idempotent, so a crash between them is
     * repaired by [recover] or the next checkpoint. The verified `.part` always wins over a file
     * already at the final path (a stale copy whose descriptor went SOURCE_LOST). False when a
     * concurrent user delete marked the descriptor; the row is left for deleteReceived/recovery.
     */
    private suspend fun completeRow(row: FileReceiveRow, now: Instant, out: MutableList<FileReceiveEvent>): Boolean {
        writer.close(paths.part(row.manifest.fileId))
        val adopted = fileStore.adoptReceived(paths.part(row.manifest.fileId), row.manifest)
        if (!adopted) {
            // A DELETED descriptor abandoned the receive; deleteReceived/recovery drops the row.
            check(descriptors.findById(row.manifest.fileId)?.status == FileDescriptorStatus.DELETED) {
                "receive ${row.manifest.fileId} has neither its .part nor its final file"
            }
            return false
        }
        finishReady(row, now, out)
        return true
    }

    /** The bytes are already adopted into the store: mark READY and announce it. */
    private suspend fun finishReady(row: FileReceiveRow, now: Instant, out: MutableList<FileReceiveEvent>) {
        receives.markReady(row.manifest.fileId, row.manifest.totalBytes, row.hashMismatches, now)
        out += FileReceiveEvent.Ready(row.manifest.fileId)
        AppLog.info(
            component = LogComponent.FILE,
            event = LogEvent.FILE_RECEIVE_READY,
            message = "File receive READY",
            fields = mapOf("fileId" to row.manifest.fileId),
        )
    }

    /**
     * A READY row whose descriptor is no longer HELD lost its stored bytes: the row is dropped so
     * the file can be received again, and null returned. Any other row is returned as it is, and so
     * is every row before recovery ran (a READY row may still be waiting for [recover] to adopt its
     * descriptor). Caller holds the file lock.
     */
    private suspend fun forgetLostReady(row: FileReceiveRow): FileReceiveRow? {
        if (row.status != FileReceiveStatus.READY || !recovered) return row
        if (descriptors.findById(row.manifest.fileId)?.status == FileDescriptorStatus.HELD) return row
        receives.deleteWithStaged(row.manifest.fileId)
        AppLog.info(
            component = LogComponent.FILE,
            event = LogEvent.FILE_RECEIVE_FAILED,
            message = "Received file no longer held; receiving it again",
            fields = mapOf("fileId" to row.manifest.fileId),
        )
        return null
    }

    /** A missing `.part` of an active receive: recreate it and rewind P to 0, keeping staged rows. */
    private suspend fun createEmptyPart(row: FileReceiveRow, now: Instant) {
        files.createDirectories(paths.incomingDir)
        files.openAppendWriter(paths.part(row.manifest.fileId), null).use { it.flushAndSync() }
        receives.updateProgress(row.manifest.fileId, 0L, row.hashMismatches, FileReceiveStatus.IN_FLIGHT, now)
    }

    // -- Locking --------------------------------------------------------------------

    /** One file's lock and how many callers hold or wait for it ([locksGuard] guards both). */
    private class FileLock {
        val mutex = Mutex()
        var users = 0
    }

    /** Takes a use of [fileId]'s lock; every call is paired with [releaseLock]. */
    private suspend fun acquireLock(fileId: FileId): FileLock = locksGuard.withLock {
        locks.getOrPut(fileId) { FileLock() }.also { it.users += 1 }
    }

    /** Drops a use; the last one removes the entry, so remote fileIds never accumulate locks. */
    private suspend fun releaseLock(fileId: FileId, lock: FileLock) = locksGuard.withLock {
        lock.users -= 1
        if (lock.users == 0 && locks[fileId] === lock) locks.remove(fileId)
    }

    /**
     * Runs [block] under [fileId]'s lock, then announces what it collected, also when it threw
     * part-way. Announcing is best-effort ([kotlinx.coroutines.flow.MutableSharedFlow.tryEmit]):
     * a stalled collector drops the nudge instead of parking a cancelled verb; the database is
     * the truth.
     */
    private suspend inline fun <T> withFile(fileId: FileId, block: (MutableList<FileReceiveEvent>) -> T): T {
        val lock = acquireLock(fileId)
        val out = mutableListOf<FileReceiveEvent>()
        try {
            return lock.mutex.withLock { block(out) }
        } finally {
            withContext(NonCancellable) {
                releaseLock(fileId, lock)
                for (event in out) events.tryEmit(event)
            }
        }
    }

    // -- Rows -----------------------------------------------------------------------

    private fun offeredRow(offer: FileManifest, status: FileReceiveStatus, now: Instant) = FileReceiveRow(
        manifest = offer,
        status = status,
        contiguousBytes = 0L,
        hashMismatches = 0,
        createdAt = now,
        updatedAt = now,
    )
}
