package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload

/**
 * True when [account] has a `MemberJoin` in [roomId] newer than its last removal there (not in that removal's
 * ancestry), folded or still an orphan: a join is then outstanding, so a refused join is never retried in a loop and
 * an accepted offer is never joined twice.
 */
internal suspend fun hasOutstandingJoin(
    roomRepository: RoomRepository,
    messageRepository: MessageRepository,
    roomId: RoomId,
    account: AccountId,
): Boolean {
    val removal = roomRepository.memberRowOf(roomId, account)?.removalNodeId
    return messageRepository.findRoomEventsBySender(roomId, account).any { row ->
        val payload = row.payload
        payload is DagPayload.RoomEvent &&
                runCatching { payload.decodeEvent() }.getOrNull() is RoomEventPayload.MemberJoin &&
                (removal == null || !messageRepository.isAncestorOrSelf(payload.messageId, of = removal))
    }
}
