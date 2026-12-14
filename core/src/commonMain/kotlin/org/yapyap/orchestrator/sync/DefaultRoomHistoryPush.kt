package org.yapyap.orchestrator.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.guarded
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.graph.canonicalOrder
import org.yapyap.orchestrator.fold.graph.childAdjacency
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.routing.router.MessageCarrier

/**
 * When a room's fold makes an account `ACTIVE` (any room but the global one), the devices of exactly one account push
 * it the room's history: the account that authorised the membership. That is the author of the `MemberAdd` that
 * activated it, the author(s) of the `MemberInvite` an own `MemberJoin` answered, or the room owner when neither
 * exists (an open join policy). Which node activated the account, and where its last removal was, is read off the
 * room's events in canonical order; the fold keeps neither.
 *
 * What goes is every stored DAG node (all payload kinds) in the ancestor closure of the activating node, inclusive,
 * without the closure of the account's last removal when it had one (its device already holds that part). The newest
 * [OrchestratorConfig.historyPushMax] of them are sent, oldest first in canonical order so each chains on arrival;
 * the gap pull fills anything beyond the cap or lost on the way. Dedup-safe: a node the target already holds is a
 * no-op there, so every device of the authorising account may push.
 */
internal class DefaultRoomHistoryPush(
    private val roomChanges: Flow<RoomStateChange>,
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val messageCarrier: MessageCarrier,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
) : RoomHistoryPush {
    private var job: Job? = null

    override fun start(scope: CoroutineScope) {
        if (job != null) return
        job = scope.launch {
            roomChanges.collect { change ->
                if (change is RoomStateChange.MemberAdded) {
                    guarded(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.ROOM_HISTORY_PUSHED,
                        message = "Room history push failed",
                        fields = mapOf("roomId" to change.roomId, "accountId" to change.accountId),
                    ) { onMemberAdded(change.roomId, change.accountId) }
                }
            }
        }
    }

    override suspend fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun onMemberAdded(roomId: RoomId, member: AccountId) {
        val local = localIdentity.getLocalAccountId()
        if (member == local) return
        val room = roomRepository.roomOf(roomId) ?: return
        if (room.type == RoomType.GLOBAL_CONTROL) return
        // A member added and removed in one fold emits both changes; there is nobody to push to then.
        if (roomRepository.memberRowOf(roomId, member)?.status != RoomMemberStatus.ACTIVE) return
        val rows = messageRepository.findFoldableInRoom(roomId)
        val byId = rows.associateBy { it.payload.messageId }
        val order = canonicalOrder(byId, childAdjacency(byId))
        val trace = traceMembership(order, byId, member)
        if (!isPusher(roomId, trace, local)) return
        val included = trace.activator?.let { closureOf(it, byId) } ?: byId.keys
        val held = trace.removal?.let { closureOf(it, byId) }.orEmpty()
        val nodes = order
            .filter { it in included && it !in held }
            .takeLast(config.value.historyPushMax)
            .map { byId.getValue(it).payload }
        for (node in nodes) messageCarrier.sendMessage(member, node)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.ROOM_HISTORY_PUSHED,
            message = "Pushed the room history to a new member",
            fields = mapOf("roomId" to roomId, "accountId" to member, "nodes" to nodes.size, "stored" to rows.size),
        )
    }

    /** The authorising account pushes; with none on record (an open join), the room owner does. */
    private suspend fun isPusher(roomId: RoomId, trace: MembershipTrace, local: AccountId): Boolean {
        if (trace.authorisers.isNotEmpty()) return local in trace.authorisers
        return roomRepository.memberRowOf(roomId, local)?.role == RoomMemberRole.OWNER
    }

    /**
     * Replays the membership events about [account] over [order]: the node that last made it `ACTIVE`, who authorised
     * that, and the node that last removed or banned it while it was `ACTIVE`. Authorisation is not judged here (the
     * fold does that); a stray event only makes the wrong account push, which the receiver's dedup absorbs.
     */
    private fun traceMembership(
        order: List<MessageId>,
        byId: Map<MessageId, StoredMessage>,
        account: AccountId,
    ): MembershipTrace {
        var active = false
        var activator: MessageId? = null
        var authorisers = emptySet<AccountId>()
        var removal: MessageId? = null
        val inviters = LinkedHashSet<AccountId>()
        for (id in order) {
            val payload = byId.getValue(id).payload as? DagPayload.RoomEvent ?: continue
            val event = runCatching { payload.decodeEvent() }.getOrNull()
            val author = payload.senderAccountId
            if (event is RoomEventPayload.RoomCreated) {
                if (account in event.initialMemberIds || account == (event.owner ?: author)) {
                    active = true
                    activator = id
                    authorisers = setOf(author)
                }
            } else if (event is RoomEventPayload.MemberInvite && event.targetAccountId == account) {
                inviters.add(author)
            } else if (event is RoomEventPayload.MemberAdd && event.targetAccountId == account && !active) {
                active = true
                activator = id
                authorisers = setOf(author)
                inviters.clear()
            } else if (event is RoomEventPayload.MemberJoin && author == account && !active) {
                active = true
                activator = id
                authorisers = inviters.toSet()
                inviters.clear()
            } else if (event is RoomEventPayload.MemberRemove && event.targetAccountId == account) {
                if (active) removal = id else inviters.clear()
                active = false
            } else if (event is RoomEventPayload.MemberBan && event.targetAccountId == account) {
                if (active) removal = id
                active = false
            }
        }
        return MembershipTrace(activator, authorisers, removal)
    }

    /** [node] and every ancestor of it in [byId]; the rows are ancestor-closed, so nothing is missing. */
    private fun closureOf(node: MessageId, byId: Map<MessageId, StoredMessage>): Set<MessageId> {
        val seen = HashSet<MessageId>()
        val pending = ArrayDeque<MessageId>()
        pending.add(node)
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (!seen.add(id)) continue
            byId[id]?.payload?.prevIds?.let { pending.addAll(it) }
        }
        return seen
    }

    /** [activator] is null when no membership event of the account was found; [removal] when it never left. */
    private class MembershipTrace(
        val activator: MessageId?,
        val authorisers: Set<AccountId>,
        val removal: MessageId?,
    )
}
