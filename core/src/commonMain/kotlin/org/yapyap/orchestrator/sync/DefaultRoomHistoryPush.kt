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
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.routing.router.MessageCarrier

/**
 * When a room's fold makes an account `ACTIVE` (any room but the global one), the devices of the accounts that
 * authorised it push it the room's history: the fold records them with the node that admitted the account
 * ([RoomStateChange.MemberAdded.admission]: the `MemberAdd` author, the inviters an own `MemberJoin` answered, or the
 * room owner for an open join), so a device decides from the change alone, before it loads anything.
 *
 * What goes is every stored DAG node (all payload kinds) in the ancestor closure of the admitting node, inclusive,
 * without the closure of the account's previous removal when it had one (its device already holds that part). The
 * newest [OrchestratorConfig.historyPushMax] of them are sent, oldest first in canonical order so each chains on
 * arrival; the gap pull fills anything beyond the cap or lost on the way. Dedup-safe: a node the target already holds
 * is a no-op there, so every device of an authorising account may push.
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
                    ) { onMemberAdded(change) }
                }
            }
        }
    }

    override suspend fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun onMemberAdded(change: RoomStateChange.MemberAdded) {
        val local = localIdentity.getLocalAccountId()
        val admission = change.admission ?: return
        val member = change.accountId
        val roomId = change.roomId
        if (member == local || local !in admission.authorisers) return
        val room = roomRepository.roomOf(roomId) ?: return
        if (room.type == RoomType.GLOBAL_CONTROL) return
        // A member added and removed in one fold emits both changes; there is nobody to push to then.
        if (roomRepository.memberRowOf(roomId, member)?.status != RoomMemberStatus.ACTIVE) return
        val rows = messageRepository.findAncestorClosure(admission.nodeId, change.previousRemovalNodeId)
        val byId = rows.associateBy { it.payload.messageId }
        val nodes = canonicalOrder(byId, childAdjacency(byId))
            .takeLast(config.value.historyPushMax)
            .map { byId.getValue(it).payload }
        for (node in nodes) messageCarrier.sendMessage(member, node, audienceOf(node))
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.ROOM_HISTORY_PUSHED,
            message = "Pushed the room history to a new member",
            fields = mapOf("roomId" to roomId, "accountId" to member, "nodes" to nodes.size, "stored" to rows.size),
        )
    }
}
