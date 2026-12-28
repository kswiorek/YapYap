package org.yapyap.routing.message

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.SyncPayload
import org.yapyap.routing.candidate.AskingState
import org.yapyap.routing.candidate.AttemptExecutor
import org.yapyap.routing.candidate.AttemptState
import org.yapyap.routing.candidate.BuiltAttempt
import org.yapyap.routing.candidate.CandidateLedger
import org.yapyap.routing.candidate.CandidateRequestCore
import org.yapyap.routing.candidate.CandidateStrategy
import org.yapyap.routing.candidate.OutboxAttemptStrategy
import org.yapyap.routing.candidate.SuccessAction
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.message.port.SyncPayloadProvider
import org.yapyap.routing.outbound.OutboxProcessor
import org.yapyap.routing.policy.SyncPeerPolicy
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.OutboxOutcome
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.store.OutboxTag
import org.yapyap.routing.store.SyncAttemptStore
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Asks candidate devices for each pending sync — the pull path of messages, one device per
 * attempt. What to ask for and which accounts may hold it come from [SyncPayloadProvider]; this
 * decides which device and when.
 *
 * Only devices with an open link are asked; with none, the candidates' links are nudged and
 * the sync waits until one comes up ([PeerLinks.linkUps][org.yapyap.routing.link.PeerLinks.linkUps]
 * makes it due at once).
 *
 * Each attempt is one sync request handed to the outbox (tag [OutboxTag.Sync]) with a
 * short lifetime, and its outcome comes back through [onAttemptOutcome]:
 * - a decline ([PacketNackReason.DECLINED][org.yapyap.protocol.envelopes.PacketNackReason.DECLINED],
 *   or `UNSUPPORTED_TYPE` from a build that can't serve) rules that device out for this sync;
 * - expiry or any other NACK leaves the device askable but behind other candidates;
 * either way the next candidate is asked at once if there is one. An ACK leaves the backoff
 * to schedule the next attempt, since the answer is already on its way.
 */
internal class MessagePullProcessor(
    private val ctx: RoutingContext,
    attempts: SyncAttemptStore,
    syncs: SyncPayloadProvider,
    envelopes: OutboundMessenger,
    outboxProcessor: OutboxProcessor,
    peerPolicy: SyncPeerPolicy,
    maxIdlePoll: StateFlow<Duration>,
    linkKeeper: LinkKeeper,
) {
    private val strategy = MessagePullStrategy(ctx, attempts, syncs, envelopes, outboxProcessor)
    private val core = CandidateRequestCore(
        ctx = ctx,
        strategy = strategy,
        peerPolicy = peerPolicy,
        executor = AttemptExecutor.Outbox(outboxProcessor, strategy),
        maxIdlePoll = maxIdlePoll,
        linkKeeper = linkKeeper,
    )

    fun runIn(scope: CoroutineScope): Job = core.runIn(scope)

    fun wake() = core.wake()

    /** Whether a sync is being asked for, or waits for its first attempt ([NodeActivity.syncing]). */
    val active: Flow<Boolean> = core.activity.map { it.isNotEmpty() }.distinctUntilChanged()

    /** Starts asking for [syncId] (idempotent). */
    suspend fun start(syncId: SyncId, firstAttemptAt: Instant) = core.start(syncId, firstAttemptAt)

    /** [syncId]'s message is here; whether a device had been asked for it. */
    suspend fun end(syncId: SyncId): Boolean {
        val asked = core.activity.value[syncId] != AskingState.DUE
        core.forgetExternal(syncId)
        return asked
    }

    /** Asks for those of [syncIds] now that still wait for their first attempt. */
    suspend fun hurry(syncIds: Collection<SyncId>) = core.hurry(syncIds)

    /**
     * [account] asserts it can serve [syncId] after all. When every candidate device has
     * declined (the sync is inert), its devices may be asked again; mid-round rotation
     * is left alone, so one candidate cannot hog the requests while others never get a turn.
     */
    suspend fun reopen(syncId: SyncId, account: AccountId) =
        core.reopen(syncId, ctx.devices.getAllPeerDevicesForAccount(account, Audience.EVERYONE))

    /** How one attempt's outbox entry ended. */
    suspend fun onAttemptOutcome(outcome: OutboxOutcome) = core.onAttemptOutcome(outcome)
}

/** The pull path's plug into the shared candidate core: the ledger, request bytes, ACK-is-quiet. */
private class MessagePullStrategy(
    private val ctx: RoutingContext,
    store: SyncAttemptStore,
    private val syncs: SyncPayloadProvider,
    private val envelopes: OutboundMessenger,
    private val outboxProcessor: OutboxProcessor,
) : CandidateStrategy<SyncId>, OutboxAttemptStrategy<SyncId> {
    override val ledger: CandidateLedger<SyncId> = store.candidateLedger()

    override suspend fun candidateDevices(id: SyncId): List<PeerId> =
        ctx.devices.getAllPeerDevicesForAccounts(syncs.syncCandidates(id), Audience.EVERYONE)
            .filter { it != ctx.localDeviceId }

    override suspend fun idsWithCandidate(device: PeerId): List<SyncId> =
        ctx.devices.getAccountIdForDevice(device)?.let { syncs.syncsWithCandidate(it) }.orEmpty()

    override fun retryDelay(id: SyncId, attempts: Int): Duration =
        ctx.routerConfig.value.candidateRetryDelayAfter(attempts)

    override suspend fun isWanted(id: SyncId): Boolean = syncs.syncRequest(id) != null

    override suspend fun buildAttempt(id: SyncId, device: PeerId, now: Instant): BuiltAttempt? {
        val request: SyncPayload.Request = syncs.syncRequest(id) ?: return null
        val envelope = envelopes.buildEnvelope(device, request, ctx.routerConfig.value.syncAttemptTimeout)
        return BuiltAttempt(envelope, OutboxTag.Sync(id))
    }

    override suspend fun attemptState(id: SyncId): AttemptState =
        if (outboxProcessor.hasQueued(OutboxTag.Sync(id))) AttemptState.Pending else AttemptState.None

    override suspend fun resolveOutcome(outcome: OutboxOutcome): SyncId? =
        (outcome.tag as? OutboxTag.Sync)?.syncId

    override suspend fun onSuccess(id: SyncId, device: PeerId): SuccessAction = SuccessAction.Done
}
