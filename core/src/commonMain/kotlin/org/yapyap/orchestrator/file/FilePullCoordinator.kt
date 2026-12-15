package org.yapyap.orchestrator.file

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.metadata.PROFILE_IMAGE_MIME_TYPES
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.MetadataReader
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.LargeFileAbortReason
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.FileCancelReason
import org.yapyap.routing.file.port.FileCarrier
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileFailureReason
import org.yapyap.routing.file.port.FileReceiveEnd
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * File pull trigger (design §9): decides whether this device wants a file, keeps the user-facing
 * trigger state (`pending_file_pulls`), and hands the trigger's origin to routing through
 * [fileCarrier]. When the ask actually runs is routing's (`file_pull_attempts`).
 *
 * The gap trigger counts time while this device runs (design §8): it tracks the last P advance
 * per file in memory on a monotonic clock started at [start], not against `updatedAt`. A long
 * sleep never fires the trigger at once.
 *
 * The media leg pulls the hot profile images ([MetadataReader.hotMedia]) once at [start] and after every
 * [mediaChanges] emission. It checks size against [mediaMaxBytes] and the raster image MIME type ([PROFILE_IMAGE_MIME_TYPES]) itself:
 * validation lives with the consumer (decision A6), not in the fold. A ref is pulled only when its scope room is
 * GLOBAL or one where the local account is ACTIVE: a control room can write refs under its own scope only, and a
 * member of one space is not made to fetch another's media.
 */
internal class DefaultFilePullCoordinator(
    private val pending: PendingFilePullStore,
    private val receives: FileReceiveReader,
    private val descriptors: FileDescriptorReader,
    private val control: FileReceiveControl,
    private val fileStore: FileStore,
    private val fileCarrier: FileCarrier,
    private val pipeline: InboundMessagePipeline,
    private val receiveEvents: Flow<FileReceiveEvent>,
    private val config: StateFlow<OrchestratorConfig>,
    private val media: MetadataReader,
    private val rooms: RoomRepository,
    private val localIdentity: LocalIdentity,
    private val mediaChanges: Flow<Unit>,
    private val mediaMaxBytes: StateFlow<Long>,
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : FileUserControl {
    private val jobs = mutableListOf<Job>()
    private val gapMarks = mutableMapOf<FileId, GapMark>()
    private val progressGuard = Mutex()

    fun start(scope: CoroutineScope) {
        check(jobs.isEmpty()) { "FilePullCoordinator already started" }
        jobs += scope.launch {
            pipeline.ingestResults.collect { result ->
                guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "File pull trigger from ingest failed",
                ) { onIngest(result.payload) }
            }
        }
        jobs += scope.launch {
            fileCarrier.fileEvents.collect { event ->
                guarded(LogComponent.FILE, LogEvent.FILE_TASK_FAILED, "File pull event failed") {
                    onFileEvent(event)
                }
            }
        }
        jobs += scope.launch {
            receiveEvents.collect { event ->
                when (event) {
                    is FileReceiveEvent.Progress -> {
                        // Reset the gap mark only when P advances: suffix chunks staging behind a
                        // stuck gap must not suppress STALLED.
                        val advanced = progressGuard.withLock {
                            val mark = gapMarks[event.fileId]
                            if (mark == null || event.contiguousBytes > mark.contiguousBytes) {
                                gapMarks[event.fileId] = GapMark(timeSource.markNow(), event.contiguousBytes)
                                true
                            } else {
                                false
                            }
                        }
                        // A progressing transfer covers the grace period: drop a pending pull while
                        // bytes arrive (design §9 trigger condition).
                        if (advanced) {
                            guarded(
                                LogComponent.FILE,
                                LogEvent.FILE_TASK_FAILED,
                                "Dropping covered pending pull failed",
                                mapOf("fileId" to event.fileId),
                            ) {
                                val row = receives.find(event.fileId)
                                if (row != null && row.status == FileReceiveStatus.IN_FLIGHT) {
                                    pending.drop(event.fileId)
                                }
                            }
                        }
                    }

                    is FileReceiveEvent.Ready -> {
                        progressGuard.withLock { gapMarks.remove(event.fileId) }
                        guarded(
                            LogComponent.FILE,
                            LogEvent.FILE_TASK_FAILED,
                            "Dropping the pull of a ready file failed",
                            mapOf("fileId" to event.fileId),
                        ) { pending.drop(event.fileId) }
                        answerTransferAuthors(event.fileId, FileReceiveEnd.Ready)
                    }

                    is FileReceiveEvent.Failed -> {
                        progressGuard.withLock { gapMarks.remove(event.fileId) }
                        answerTransferAuthors(
                            event.fileId,
                            FileReceiveEnd.Cancelled(event.reason.toCancelReason()),
                        )
                    }
                }
            }
        }
        jobs += scope.launch {
            guarded(LogComponent.FILE, LogEvent.FILE_TASK_FAILED, "Pulling hot media at start failed") {
                pullHotMedia()
            }
            mediaChanges.collect {
                guarded(LogComponent.FILE, LogEvent.FILE_TASK_FAILED, "Pulling hot media failed") {
                    pullHotMedia()
                }
            }
        }
        jobs += scope.launch {
            // Every active receive gets a fresh mark at start, so a long sleep never
            // fires the gap trigger at once.
            guarded(LogComponent.FILE, LogEvent.FILE_TASK_FAILED, "Seeding gap-trigger marks failed") {
                val active = receives.active()
                progressGuard.withLock {
                    for (row in active) {
                        gapMarks[row.fileId] = GapMark(timeSource.markNow(), row.contiguousBytes)
                    }
                }
            }
            while (true) {
                // Also the startup re-fire: every pending row is re-armed unconditionally;
                // routing's attempt row keeps its schedule, so this costs at most a wake.
                guarded(
                    LogComponent.FILE,
                    LogEvent.FILE_TASK_FAILED,
                    "File pull sweep failed; will retry",
                ) { sweep(clock.now()) }
                delay(config.value.fileSweepInterval)
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    private suspend fun onIngest(payload: DagPayload) {
        val text = payload as? DagPayload.Text ?: return
        if (text.attachments.isEmpty()) return
        // The orchestrator's only size decision: fetch automatically or wait for the user.
        // It is about the user's attention and disk, not the router's small/large boundary.
        for (attachment in text.attachments) {
            // Above the limit nothing is stored and no pull row exists: the GUI offers a download click.
            if (attachment.totalBytes <= config.value.autoDownloadMaxBytes) maybePull(attachment.fileId)
        }
    }

    private suspend fun pullHotMedia() {
        val local = localIdentity.getLocalAccountId()
        for (stored in media.hotMedia()) {
            if (!isEntitledTo(stored.scopeRoom, local)) continue
            val ref = stored.ref
            if (ref.totalBytes <= mediaMaxBytes.value && ref.mimeType in PROFILE_IMAGE_MIME_TYPES) maybePull(ref.fileId)
        }
    }

    /** Account media (GLOBAL) is for every chain member; any other scope's media only for its ACTIVE members. */
    private suspend fun isEntitledTo(scopeRoom: RoomId, local: AccountId): Boolean =
        scopeRoom == RoomId.GLOBAL || rooms.memberRowOf(scopeRoom, local)?.status == RoomMemberStatus.ACTIVE

    /**
     * What this file's rows say about a pull row (Point 10): `Held` and `Receiving` need none,
     * `Ended` drops one, and `Missing` (no receive yet, or a stalled one) arms it.
     */
    private suspend fun pullNeed(fileId: FileId): PullNeed {
        when (descriptors.findById(fileId)?.status) {
            FileDescriptorStatus.HELD -> return PullNeed.Held
            FileDescriptorStatus.DELETED -> return PullNeed.Ended
            FileDescriptorStatus.SOURCE_LOST, null -> Unit
        }
        val row = receives.find(fileId) ?: return PullNeed.Missing
        return when (row.status) {
            FileReceiveStatus.READY -> PullNeed.Held
            FileReceiveStatus.IN_FLIGHT -> PullNeed.Receiving
            FileReceiveStatus.STALLED -> PullNeed.Missing
            FileReceiveStatus.FAILED,
            FileReceiveStatus.DECLINED,
            FileReceiveStatus.NO_SPACE,
                -> PullNeed.Ended
        }
    }

    private suspend fun maybePull(fileId: FileId) {
        when (pullNeed(fileId)) {
            PullNeed.Held, PullNeed.Ended -> pending.drop(fileId)
            PullNeed.Receiving -> Unit
            PullNeed.Missing -> {
                if (pending.find(fileId)?.status == PendingFilePullStatus.PENDING) return
                // Only the trigger state lives here; routing owns the attempt schedule.
                pending.upsertPending(fileId, clock.now())
                fileCarrier.startFilePull(fileId, immediate = false)
            }
        }
    }

    override suspend fun downloadFile(fileId: FileId) {
        when (descriptors.findById(fileId)?.status) {
            // Bytes gone behind a HELD row (removed by hand) go SOURCE_LOST and are fetched again.
            FileDescriptorStatus.HELD -> if (fileStore.verifyHeld(fileId)) return
            FileDescriptorStatus.DELETED -> fileStore.clearDeleted(fileId)
            FileDescriptorStatus.SOURCE_LOST, null -> Unit
        }
        val now = clock.now()
        if (!control.reopen(fileId)) return
        pending.upsertPending(fileId, now)
        fileCarrier.startFilePull(fileId, immediate = true)
    }

    override suspend fun cancelDownload(fileId: FileId) {
        fileCarrier.abortLargeFile(fileId, LargeFileAbortReason.CANCELLED)
        pending.drop(fileId)
        control.decline(fileId, clock.now())
    }

    override suspend fun deleteFile(fileId: FileId) {
        if (descriptors.findById(fileId) == null) return
        control.markFileDeleted(fileId)
        fileCarrier.abortLargeFile(fileId, LargeFileAbortReason.CANCELLED)
        pending.drop(fileId)
        answerTransferAuthors(fileId, FileReceiveEnd.Cancelled(FileCancelReason.DECLINED))
        control.deleteReceived(fileId)
    }

    private suspend fun sweep(now: Instant) {
        // An accepted OFFER covers the push window: a progressing transfer needs no REQUEST.
        // Drop pending rows for IN_FLIGHT receives instead of re-arming the router.
        for (row in pending.pending()) {
            when (pullNeed(row.fileId)) {
                PullNeed.Held, PullNeed.Receiving, PullNeed.Ended -> pending.drop(row.fileId)
                PullNeed.Missing -> fileCarrier.startFilePull(row.fileId, immediate = false)
            }
        }
        // Gap trigger: an IN_FLIGHT receive whose prefix has not advanced for fileStallTimeout
        // (measured on the monotonic clock while this device runs) goes STALLED and re-opens
        // the REQUEST with held coverage. Live transfers are left alone; a live large fetch
        // is ended with an ABORT since a dead source cannot be superseded.
        val stallAfter = config.value.fileStallTimeout
        val active = receives.active()
        // Receives that ended without a Ready or Failed event (declined) leave their
        // marks behind: only active receives keep one.
        val activeIds = active.map { it.fileId }.toSet()
        progressGuard.withLock { gapMarks.keys.retainAll(activeIds) }
        for (row in active) {
            if (row.status != FileReceiveStatus.IN_FLIGHT) continue
            // A receive with no mark yet (an accepted OFFER that never sent a byte) starts its
            // gap window now.
            val mark = progressGuard.withLock {
                gapMarks.getOrPut(row.fileId) { GapMark(timeSource.markNow(), row.contiguousBytes) }
            }
            if (mark.at.elapsedNow() < stallAfter) continue
            if (control.markStalled(row.fileId, now)) {
                // A large pull ends; for a small file there is no large fetch and this is a no-op.
                fileCarrier.abortLargeFile(row.fileId, LargeFileAbortReason.STALLED)
                // A fresh stall re-opens the pull at once, even one that ran out of holders
                // before. Later sweeps re-arm it like any pending row, so routing's backoff holds.
                pending.upsertPending(row.fileId, now)
                fileCarrier.startFilePull(row.fileId, immediate = true)
            }
            progressGuard.withLock {
                gapMarks[row.fileId] = GapMark(timeSource.markNow(), row.contiguousBytes)
            }
        }
        // Stalled by a block mismatch: nothing asked for it yet. A PENDING row is re-armed by the
        // first loop; an UNAVAILABLE one (every holder declined) stays terminal until a new
        // message or the user re-opens it.
        for (row in active) {
            if (row.status != FileReceiveStatus.STALLED || pending.find(row.fileId) != null) continue
            pending.upsertPending(row.fileId, now)
            fileCarrier.startFilePull(row.fileId, immediate = true)
        }
    }

    private suspend fun onFileEvent(event: FileEvent) {
        val now = clock.now()
        when (event) {
            is FileEvent.RequestSatisfied -> pending.drop(event.fileId)
            is FileEvent.RequestUnavailable -> pending.setUnavailable(event.fileId, now)
            is FileEvent.NoDirectConnection -> {
                AppLog.debug(
                    component = LogComponent.FILE,
                    event = LogEvent.FILE_TASK_FAILED,
                    message = "Large fetch has no direct connection; the pull stays pending",
                    fields = mapOf("fileId" to event.fileId),
                )
            }

            is FileEvent.OutgoingProgress,
            is FileEvent.Failed,
            is FileEvent.ServeStarted,
            is FileEvent.OutgoingHandedOff,
            is FileEvent.OutgoingComplete,
                -> Unit
        }
    }

    /**
     * The receive ended: routing answers the transfer authors. The orchestrator decides
     * *when* (it owns receive lifecycle); routing owns the signaling and its rows.
     */
    private suspend fun answerTransferAuthors(fileId: FileId, end: FileReceiveEnd) {
        // Politeness only: the authors' transfers end on their own TTL.
        guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "Answering the transfer authors of an ended receive failed",
            mapOf("fileId" to fileId),
        ) { fileCarrier.endIncoming(fileId, end) }
    }
}

/** What a file's rows say about whether this device needs a pull row (Point 10). */
private enum class PullNeed {
    Held,
    Receiving,
    Ended,
    Missing,
}

/** The gap trigger's mark for one file: the last P advance and when it happened. */
private data class GapMark(
    val at: TimeMark,
    val contiguousBytes: Long,
)

private fun FileFailureReason.toCancelReason(): FileCancelReason = when (this) {
    FileFailureReason.DECLINED -> FileCancelReason.DECLINED
    FileFailureReason.NO_SPACE -> FileCancelReason.NO_SPACE
    FileFailureReason.EXPIRED,
    FileFailureReason.CANCELLED,
    FileFailureReason.ENDED,
    FileFailureReason.FAILED,
        -> FileCancelReason.ABORT
}
