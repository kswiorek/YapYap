package org.yapyap.orchestrator.space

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
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.routing.router.MessageCarrier

/**
 * When a control room's fold makes an account `ACTIVE`, exactly one account's devices push it the control history:
 * the inviter's (an account that wrote a `MemberInvite` for it), or the space owner's for a join no invite preceded (an
 * offer shared in an open space). Every foldable control node goes, oldest first in canonical order so each chains on
 * arrival, at most [OrchestratorConfig.spaceHistoryPushMax] of them; frontier sync fills anything beyond or lost.
 * Dedup-safe: a node the joiner already holds is a no-op there.
 */
internal class DefaultSpaceHistoryPush(
    private val roomChanges: Flow<RoomStateChange>,
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
    private val messageCarrier: MessageCarrier,
    private val localIdentity: LocalIdentity,
    private val config: StateFlow<OrchestratorConfig>,
) : SpaceHistoryPush {
    private var job: Job? = null

    override fun start(scope: CoroutineScope) {
        if (job != null) return
        job = scope.launch {
            roomChanges.collect { change ->
                if (change is RoomStateChange.MemberAdded) {
                    guarded(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.SPACE_HISTORY_PUSHED,
                        message = "Space history push failed",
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

    private suspend fun onMemberAdded(roomId: RoomId, joiner: AccountId) {
        val local = localIdentity.getLocalAccountId()
        if (joiner == local || roomRepository.roomOf(roomId)?.type != RoomType.SPACE_CONTROL) return
        val rows = messageRepository.findFoldableInRoom(roomId)
        if (!isPusher(roomId, rows, joiner, local)) return
        val byId = rows.associateBy { it.payload.messageId }
        val nodes = canonicalOrder(byId, childAdjacency(byId))
            .take(config.value.spaceHistoryPushMax)
            .map { byId.getValue(it).payload }
        for (node in nodes) messageCarrier.sendMessage(joiner, node)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.SPACE_HISTORY_PUSHED,
            message = "Pushed the control history to a new space member",
            fields = mapOf("spaceId" to roomId, "accountId" to joiner, "nodes" to nodes.size, "held" to rows.size),
        )
    }

    /** The inviter pushes; with no invite for [joiner], the space owner does. */
    private suspend fun isPusher(
        roomId: RoomId,
        rows: List<StoredMessage>,
        joiner: AccountId,
        local: AccountId
    ): Boolean {
        val inviters = rows.mapNotNull { row ->
            val payload = row.payload as? DagPayload.RoomEvent ?: return@mapNotNull null
            val event = runCatching { payload.decodeEvent() }.getOrNull() as? RoomEventPayload.MemberInvite
            payload.senderAccountId.takeIf { event?.targetAccountId == joiner }
        }
        if (inviters.isNotEmpty()) return local in inviters
        return roomRepository.memberRowOf(roomId, local)?.role == RoomMemberRole.OWNER
    }
}
