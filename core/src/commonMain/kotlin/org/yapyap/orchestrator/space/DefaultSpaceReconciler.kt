package org.yapyap.orchestrator.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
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
import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Passes run one at a time (a mutex, so a direct [reconcile] never overlaps the worker): a commit enqueues
 * its space, and a space already queued is not queued twice. Every write goes through the room projector's publish helpers, whose commits
 * enqueue the space again; that pass finds the room converged, so the loop ends (each correction
 * changes the room toward a fixed target).
 *
 * Cause: every room event cites the newest node of the local control DAG — the control view the
 * correction was computed from. A device that does not hold a room change's cause is behind that
 * view: it holds the key back for at most [OrchestratorConfig.staleCauseWait] and syncs the cause from the
 * room's admins (stale-view check, §C.5).
 */
internal class DefaultSpaceReconciler(
    private val roomEventProjector: RoomEventProjector,
    private val roomRepository: RoomRepository,
    private val spaceRepository: SpaceRepository,
    /** Offers are read from the store; a used one is dismissed through the inbox so its flow follows. */
    private val offerInbox: SpaceOfferInbox,
    private val messageRepository: MessageRepository,
    private val syncCoordinator: SyncCoordinator,
    private val localIdentity: LocalIdentity,
    private val views: SpaceViewReader,
    private val orchestratorConfig: StateFlow<OrchestratorConfig>,
    private val roomChanges: Flow<RoomStateChange>,
    private val clock: Clock = Clock.System,
) : SpaceReconciler {

    private val queue = Channel<SpaceId>(Channel.UNLIMITED)
    private val queueMutex = Mutex()
    private val queued = LinkedHashSet<SpaceId>()

    /** Serializes passes, whether the worker or a caller of [reconcile] runs them; guards the pass state below. */
    private val passMutex = Mutex()

    /** When each waiting correction was first planned: corrections after another account's action wait out the grace. */
    private val firstPlanned = HashMap<Pair<RoomId, RoomCorrection>, Instant>()

    /** Per space: when this device first saw each cited control node missing; a correction waits [OrchestratorConfig.staleCauseWait] for it. */
    private val causeFirstMissing = HashMap<SpaceId, HashMap<MessageId, Instant>>()

    /** Per space: the one pending wakeup, at the earliest deadline a pass found; replaced when an earlier one appears. */
    private val wakeups = HashMap<SpaceId, Wakeup>()

    private class Wakeup(val deadline: Instant, val job: Job)

    private val jobs = ArrayList<Job>()
    private var scope: CoroutineScope? = null

    override fun start(scope: CoroutineScope) {
        if (jobs.isNotEmpty()) return
        this.scope = scope
        jobs += scope.launch {
            for (spaceId in queue) {
                queueMutex.withLock { queued.remove(spaceId) }
                guarded(
                    component = LogComponent.ORCHESTRATOR,
                    event = LogEvent.SPACE_RECONCILED,
                    message = "Space reconcile pass failed",
                    fields = mapOf("spaceId" to spaceId.roomId),
                ) { reconcile(spaceId) }
            }
        }
        jobs += scope.launch {
            roomChanges.collect { change -> spaceOf(change)?.let { enqueue(it) } }
        }
        jobs += scope.launch {
            for (roomId in roomRepository.allChatRoomIds()) {
                if (roomRepository.roomOf(roomId)?.type == RoomType.SPACE_CONTROL) enqueue(SpaceId(roomId))
            }
        }
    }

    override suspend fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        scope = null
        passMutex.withLock {
            wakeups.values.forEach { it.job.cancel() }
            wakeups.clear()
        }
    }

    private suspend fun enqueue(spaceId: SpaceId) {
        val added = queueMutex.withLock { queued.add(spaceId) }
        if (added) queue.send(spaceId)
    }

    private suspend fun spaceOf(change: RoomStateChange): SpaceId? {
        if (change is RoomStateChange.SpaceChanged) return change.spaceId
        val room = roomRepository.roomOf(change.roomId) ?: return null
        return if (room.type == RoomType.SPACE_CONTROL) SpaceId(room.roomId) else room.spaceId
    }

    override suspend fun reconcile(spaceId: SpaceId) = passMutex.withLock { pass(spaceId) }

    private suspend fun pass(spaceId: SpaceId) {
        val control = views.control(spaceId) ?: return
        val local = localIdentity.getLocalAccountId()
        val spaceOwner = control.owner ?: return
        val head = controlHead(spaceId)
        val actingHere = head?.senderAccountId == local
        val localInSpace = control.members[local]?.status == RoomMemberStatus.ACTIVE
        val planned = HashSet<Pair<RoomId, RoomCorrection>>()
        val missingCauses = HashSet<MessageId>()
        val linked = views.linkedRooms(control)
        for (view in linked) {
            val desired = SpaceDesiredState.desiredRoom(control, view.room)
            for (correction in SpaceDesiredState.corrections(desired, view, local, localInSpace, spaceOwner)) {
                if (isStale(correction, view, spaceId, missingCauses)) continue
                val key = view.roomId to correction
                planned += key
                if (!actingHere && !isOwn(correction) && !graceElapsed(key, spaceId)) continue
                execute(view, correction, head?.messageId, spaceId)
            }
        }
        // A correction no longer planned starts its grace afresh if it comes back.
        val linkedIds = linked.map { it.roomId }.toSet()
        firstPlanned.keys.removeAll { it.first in linkedIds && it !in planned }
        causeFirstMissing[spaceId]?.keys?.retainAll(missingCauses)
        joinFromOffers(spaceId, control, local)
    }

    // ------------------------------------------------------------------
    // Holding back: stale views and the grace
    // ------------------------------------------------------------------

    /**
     * The stale-view check: the room's latest change on the correction's key cites a control node
     * this device does not hold, so its control view is behind. Holds the key back and syncs the cause
     * from the room's admins — once, when first seen missing — but only for [OrchestratorConfig.staleCauseWait]:
     * the cause is an unauthenticated claim, so a node that never arrives can delay a correction, not block it.
     * A held node counts whatever room it is in, since only its absence holds a correction back.
     */
    private suspend fun isStale(
        correction: RoomCorrection,
        view: RoomView,
        spaceId: SpaceId,
        missingCauses: MutableSet<MessageId>,
    ): Boolean {
        val cause = when (correction) {
            is RoomCorrection.Add -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.Invite -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.Remove -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.Ban -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.Unban -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.GrantAdmin -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.RevokeAdmin -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.SetExtraBits -> view.members[correction.target]?.causeNodeId
            is RoomCorrection.SetDefaultBits,
            is RoomCorrection.SetJoinPolicy,
            is RoomCorrection.SetArchived -> view.room.settings.cause

            RoomCorrection.Join, is RoomCorrection.Leave -> null
        } ?: return false
        if (messageRepository.findById(cause) != null) return false
        missingCauses += cause
        val now = clock.now()
        val firstMissing = causeFirstMissing.getOrPut(spaceId) { HashMap() }
        val since = firstMissing[cause] ?: now.also {
            firstMissing[cause] = it
            requestCause(cause, view, spaceId)
        }
        val deadline = since + orchestratorConfig.value.staleCauseWait
        if (deadline <= now) return false
        scheduleWakeup(spaceId, deadline)
        return true
    }

    private suspend fun requestCause(cause: MessageId, view: RoomView, spaceId: SpaceId) {
        val admins = view.members.values
            .filter { it.status == RoomMemberStatus.ACTIVE && it.role != RoomMemberRole.MEMBER }
            .map { it.accountId }
            .toSet()
        syncCoordinator.requestFrontierSync(spaceId.roomId, listOf(cause), candidates = admins)
    }

    /** The local account's own joins and leaves never fight anyone, so they never wait. */
    private fun isOwn(correction: RoomCorrection): Boolean =
        correction == RoomCorrection.Join || correction is RoomCorrection.Leave

    /** True once [key] has waited the grace since it was first planned; otherwise arms a wakeup for then. */
    private fun graceElapsed(key: Pair<RoomId, RoomCorrection>, spaceId: SpaceId): Boolean {
        val now = clock.now()
        val since = firstPlanned.getOrPut(key) { now }
        val deadline = since + orchestratorConfig.value.reconcileGrace
        if (deadline <= now) return true
        scheduleWakeup(spaceId, deadline)
        return false
    }

    /** Keeps one wakeup per space at the earliest pending [deadline]; a later pass re-arms for any later one. */
    private fun scheduleWakeup(spaceId: SpaceId, deadline: Instant) {
        val scope = scope ?: return
        val pending = wakeups[spaceId]
        if (pending != null && pending.job.isActive && pending.deadline <= deadline) return
        pending?.job?.cancel()
        val delayFor = deadline - clock.now()
        wakeups[spaceId] = Wakeup(
            deadline,
            scope.launch {
                delay(delayFor)
                enqueue(spaceId)
            },
        )
    }

    // ------------------------------------------------------------------
    // Writing
    // ------------------------------------------------------------------

    private suspend fun execute(view: RoomView, correction: RoomCorrection, cause: MessageId?, spaceId: SpaceId) {
        val roomId = view.roomId
        when (correction) {
            is RoomCorrection.Add -> roomEventProjector.publishMemberAdd(roomId, correction.target, cause)
            is RoomCorrection.Invite -> roomEventProjector.publishMemberInvite(roomId, correction.target, cause)
            is RoomCorrection.Remove -> roomEventProjector.publishMemberRemove(roomId, correction.target, null, cause)
            is RoomCorrection.Ban -> roomEventProjector.publishMemberBan(roomId, correction.target, cause)
            is RoomCorrection.Unban -> roomEventProjector.publishMemberUnban(roomId, correction.target, cause)
            is RoomCorrection.GrantAdmin -> roomEventProjector.publishAddAdmin(roomId, correction.target, cause)
            is RoomCorrection.RevokeAdmin -> roomEventProjector.publishRemoveAdmin(roomId, correction.target, cause)
            is RoomCorrection.SetExtraBits ->
                roomEventProjector.publishSetAccess(roomId, correction.target, correction.bits, cause)

            is RoomCorrection.SetDefaultBits ->
                roomEventProjector.publishSetting(roomId, RoomSettingEntries.defaultBits(correction.bits), cause)

            is RoomCorrection.SetJoinPolicy ->
                roomEventProjector.publishSetting(roomId, RoomSettingEntries.joinPolicy(correction.policy), cause)

            is RoomCorrection.SetArchived ->
                roomEventProjector.publishSetting(roomId, RoomSettingEntries.archived(correction.archived), cause)

            is RoomCorrection.Leave -> roomEventProjector.publishMemberRemove(
                roomId,
                localIdentity.getLocalAccountId(),
                correction.successor,
                cause,
            )

            RoomCorrection.Join -> joinHeldRoom(view, spaceId)
        }
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SPACE_RECONCILED,
            message = "Space reconciler corrected a room",
            fields = mapOf("spaceId" to spaceId.roomId, "roomId" to roomId, "correction" to correction),
        )
    }

    /**
     * The local account's own join of a room it holds: chained on the offer's parents for the room
     * when it has them, otherwise on the room's frontier here. At most one outstanding join per room.
     */
    private suspend fun joinHeldRoom(view: RoomView, spaceId: SpaceId) {
        val local = localIdentity.getLocalAccountId()
        if (hasOutstandingJoin(view.roomId, local)) return
        val offer = spaceRepository.offers().firstOrNull { it.spaceId == spaceId && view.roomId in it.roomParents }
        val parents = offer?.roomParents?.get(view.roomId)
            ?: messageRepository.findRoomFrontier(view.roomId).map { it.payload.messageId }
        if (parents.isEmpty()) return
        joinRoom(roomEventProjector, syncCoordinator, view.roomId, parents, joinCandidates(view.roomId, offer, local))
    }

    /**
     * Who to push a join to and ask for its parents: the offer's candidates and the room's ACTIVE members known
     * here, without the local account. The inviter may be offline, so any of them may serve the history.
     */
    private suspend fun joinCandidates(roomId: RoomId, offer: StoredSpaceOffer?, local: AccountId): Set<AccountId> =
        (offer?.candidates.orEmpty() + roomRepository.membersOfRoom(roomId)).toSet() - local

    /**
     * Joins from the offers of [spaceId] (§C.8): once the local account has joined the control room
     * (folded, or its join still outstanding), every offered room it is not in yet gets a join chained
     * on the offer's parents — the device need not hold the room yet. An offer goes once every
     * offered room has the local account's join, is banned there, or is unlinked in a control view that has
     * reached the offer's; a room missing from the catalog until then keeps the offer, which expires by its lifetime.
     */
    private suspend fun joinFromOffers(spaceId: SpaceId, control: ControlView, local: AccountId) {
        val offers = spaceRepository.offers().filter { it.spaceId == spaceId }
        if (offers.isEmpty()) return
        val controlRow = control.members[local]
        if (controlRow?.status == RoomMemberStatus.BANNED) return
        val joinedSpace = controlRow?.status == RoomMemberStatus.ACTIVE || hasOutstandingJoin(spaceId.roomId, local)
        if (!joinedSpace) return
        for (offer in offers) {
            var complete = true
            for ((roomId, parents) in offer.roomParents) {
                if (roomId !in control.catalog.links) {
                    // Unlinked only counts once the control DAG has reached the offer's view; before that the catalog may be partial.
                    complete = complete && offer.controlParents.all { messageRepository.findById(it) != null }
                    continue
                }
                val row = roomRepository.memberRowOf(roomId, local)
                if (row?.status == RoomMemberStatus.ACTIVE || hasOutstandingJoin(roomId, local)) continue
                if (row?.status == RoomMemberStatus.BANNED) continue
                if (parents.isEmpty()) {
                    complete = false
                    continue
                }
                joinRoom(roomEventProjector, syncCoordinator, roomId, parents, joinCandidates(roomId, offer, local))
                complete = complete && hasOutstandingJoin(roomId, local)
            }
            if (complete) offerInbox.dismiss(offer.spaceId, offer.inviter)
        }
    }

    // ------------------------------------------------------------------
    // Reads
    // ------------------------------------------------------------------

    /** The newest node of the control DAG's chainable frontier: the control view a correction is computed from. */
    private suspend fun controlHead(spaceId: SpaceId): DagPayload? =
        messageRepository.findRoomFrontier(spaceId.roomId)
            .map { it.payload }
            .maxWithOrNull(compareBy({ it.createdAt }, { it.messageId.value.toString() }))

    private suspend fun hasOutstandingJoin(roomId: RoomId, local: AccountId): Boolean =
        hasOutstandingJoin(roomRepository, messageRepository, roomId, local)
}
