package org.yapyap.routing.file

import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.protocol.FileId
import org.yapyap.protocol.PeerId
import org.yapyap.routing.candidate.CallOutcome
import org.yapyap.routing.candidate.CandidateLedger
import org.yapyap.routing.candidate.CandidateStrategy
import org.yapyap.routing.file.large.LargeFileService
import org.yapyap.routing.file.port.FileEvent
import org.yapyap.routing.file.port.FileRequestSource
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.link.SessionOutcome
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.FilePullAttemptStore
import org.yapyap.routing.store.FilePullClass
import kotlin.time.Duration

/**
 * Large-file plug into the shared candidate core (design §9, §6.6): the same
 * one-candidate-at-a-time loop as small REQUESTs, but each attempt opens a WebRTC
 * session and pulls the bytes instead of enqueueing a packet. PULL_OK plays the ACK
 * and DECLINED the DECLINED, with no WAITING state — the answer and the bytes
 * come on the same channel. An unreachable candidate is not a decline: the request
 * stays PENDING until a candidate comes online. Online-but-unconnectable is reported
 * as "no direct connection" and never falls back to Tor.
 */
internal class LargeFileStrategy(
    private val ctx: RoutingContext,
    private val pullAttempts: FilePullAttemptStore,
    private val requests: FileRequestSource,
    private val webRtcLinks: LinkKeeper,
    private val largeFiles: LargeFileService,
    private val events: MutableSharedFlow<FileEvent>,
) : CandidateStrategy<FileId> {
    override val ledger: CandidateLedger<FileId> = pullAttempts.candidateLedger(FilePullClass.LARGE)

    /** Relays are not asked (design §9): they hold no files. */
    override suspend fun candidateDevices(id: FileId): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccounts(requests.requestCandidates(id), Audience.USERS)
            .filter { it != ctx.localDeviceId }

    override suspend fun idsWithCandidate(device: PeerId): List<FileId> {
        val account = ctx.devices.getAccountIdForDevice(device) ?: return emptyList()
        return pullAttempts.idsOf(FilePullClass.LARGE).filter { id -> account in requests.requestCandidates(id) }
    }

    override fun retryDelay(id: FileId, attempts: Int): Duration =
        ctx.routerConfig.value.candidateRetryDelayAfter(attempts)

    override suspend fun isWanted(id: FileId): Boolean = requests.heldCoverage(id) != null

    override suspend fun onExhausted(id: FileId): Boolean {
        ledger.drop(id)
        emitBestEffort(FileEvent.RequestUnavailable(id))
        return true
    }

    /**
     * One pull attempt against [device]: open the session, then stream from the
     * checkpointed offset. The core records the attempt before calling, so a crash
     * mid-pull never re-asks at once; every outcome below only steers the next pass.
     * Unexpected failures propagate: the core logs them and counts the attempt unanswered.
     */
    suspend fun runPull(id: FileId, device: PeerId): CallOutcome {
        // READY meanwhile: nothing to ask for.
        val coverage = requests.heldCoverage(id) ?: return CallOutcome.Satisfied
        val link = webRtcLinks.await(device, ctx.routerConfig.value.largeFileSessionOpenTimeout)
        if (link != SessionOutcome.Connected) {
            // Timeout opening the session: offline stays PENDING silently;
            // online-but-unconnectable is "no direct connection" (never Tor).
            if (ctx.peerLinks.linksOf(device).isNotEmpty()) {
                emitBestEffort(FileEvent.NoDirectConnection(id))
            }
            return CallOutcome.NoDirectConnection
        }
        return when (largeFiles.pull(device, id, coverage.contiguousBytes)) {
            LargeFileResult.SATISFIED -> {
                emitBestEffort(FileEvent.RequestSatisfied(id))
                CallOutcome.Satisfied
            }

            LargeFileResult.DECLINED -> CallOutcome.Declined
            // The receive ended locally (no space, declined, failed): drop the row, never
            // blacklist. No satisfaction event: the GUI learns how the receive ended from the engine.
            LargeFileResult.NO_SPACE, LargeFileResult.ENDED -> CallOutcome.Satisfied
            // A block failed its hash: back to PENDING in the usual candidate order.
            LargeFileResult.MISMATCH -> CallOutcome.Unanswered
            LargeFileResult.UNANSWERED -> CallOutcome.Unanswered
            LargeFileResult.NO_DIRECT_CONNECTION -> CallOutcome.NoDirectConnection
        }
    }

    /** Best-effort event emission: a failure is logged and ignored (the attempt is already recorded). */
    private suspend fun emitBestEffort(event: FileEvent) {
        guarded(
            LogComponent.FILE,
            LogEvent.FILE_TASK_FAILED,
            "Failed to emit a large-file pull event; the attempt is already recorded",
        ) { events.emit(event) }
    }
}
