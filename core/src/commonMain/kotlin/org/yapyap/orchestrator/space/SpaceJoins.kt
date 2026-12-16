package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.fold.room.RoomEventProjector
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.sync.SyncCoordinator
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MAX_WIRE_ID_LIST
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload

/**
 * Writes the local account's join of [roomId] (a control room or a linked room) having seen [parents] (an offer's,
 * which this device need not hold), and pushes it to every device of [candidates] as well as the folded members.
 * Every join goes through here, because the two steps belong together: a join is stored locally without passing the
 * inbound pipeline, so nothing else would file gap rows for the parents this device lacks, and the projector cannot
 * ask the sync coordinator itself. Pushing the room's history back to the joiner is primary; the parents are asked
 * of [candidates] (at most [MAX_WIRE_ID_LIST] of them) through the usual frontier sync, whose rows wait the normal grace, as the backup.
 */
internal suspend fun joinRoom(
    projector: RoomEventProjector,
    syncCoordinator: SyncCoordinator,
    roomId: RoomId,
    parents: List<MessageId>,
    candidates: Set<AccountId>,
): MessageId {
    val asked = candidates.take(MAX_WIRE_ID_LIST).toSet()
    val joinId = projector.publishMemberJoin(roomId, parents, asked)
    syncCoordinator.requestFrontierSync(roomId, parents, senderAccount = null, candidates = asked)
    return joinId
}

/**
 * True while [account]'s join of [roomId] is still waiting on an answer, so a refused join is never retried in a loop
 * and an accepted offer is never joined twice. The account has a `MemberJoin` there newer than its last removal (not
 * in that removal's ancestry), and either that join is still an orphan (its history has not arrived), or every node
 * on the room's chainable frontier is the account's own (nothing from anyone else has arrived since, so a retry
 * would change nothing). A join the fold applied and ignored (closed policy, withdrawn invite) stops being
 * outstanding once a node from someone else arrives, so a fresh offer or invite can be joined.
 */
internal suspend fun hasOutstandingJoin(
    roomRepository: RoomRepository,
    messageRepository: MessageRepository,
    roomId: RoomId,
    account: AccountId,
): Boolean {
    val removal = roomRepository.memberRowOf(roomId, account)?.removalNodeId
    val joins = messageRepository.findRoomEventsBySender(roomId, account).filter { row ->
        val payload = row.payload
        payload is DagPayload.RoomEvent &&
                runCatching { payload.decodeEvent() }.getOrNull() is RoomEventPayload.MemberJoin &&
                (removal == null || !messageRepository.isAncestorOrSelf(payload.messageId, of = removal))
    }
    if (joins.isEmpty()) return false
    return joins.any { it.isOrphaned } ||
            messageRepository.findRoomFrontier(roomId).all { it.payload.senderAccountId == account }
}
