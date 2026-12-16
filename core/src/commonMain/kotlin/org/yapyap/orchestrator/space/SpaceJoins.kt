package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RoomEventPayload

/** Where the local account stands in a room it may join: the one answer every join decision reads. */
internal enum class JoinStatus {
    /** The member row is `ACTIVE`. */
    JOINED,

    /** A join the account published is still waiting on an answer; see [SpaceJoins.status]. */
    OUTSTANDING,

    /** The member row is `BANNED`. */
    BANNED,

    /** Neither joined nor waiting: a join may be written. */
    NONE,
    ;

    /** The account is in the room or its join is on its way: no join is to be written. */
    val isInOrJoining: Boolean get() = this == JOINED || this == OUTSTANDING
}

/**
 * The rules of joining a control room or a linked room, shared by the space service (accepting an offer, showing
 * offers as joining) and the reconciler (joining from offers and held rooms). The join itself is written by
 * [org.yapyap.orchestrator.fold.room.RoomEventProjector.publishMemberJoin], whose published joins the sync coordinator
 * follows up, so a caller only decides whether to join and whom to ask.
 */
internal class SpaceJoins(
    private val roomRepository: RoomRepository,
    private val messageRepository: MessageRepository,
) {

    /**
     * [account]'s standing in [roomId]. A join is [JoinStatus.OUTSTANDING] while it still waits on an answer, so a
     * refused join is never retried in a loop and an accepted offer is never joined twice: the account has a
     * `MemberJoin` there newer than its last removal (not in that removal's ancestry), and either that join is still
     * an orphan (its history has not arrived), or every node on the room's chainable frontier is the account's own
     * (nothing from anyone else has arrived since, so a retry would change nothing). A join the fold applied and
     * ignored (closed policy, withdrawn invite) stops being outstanding once a node from someone else arrives, so a
     * fresh offer or invite can be joined. The member row decides first: `ACTIVE` and `BANNED` are never outstanding.
     */
    suspend fun status(roomId: RoomId, account: AccountId): JoinStatus {
        val row = roomRepository.memberRowOf(roomId, account)
        if (row?.status == RoomMemberStatus.ACTIVE) return JoinStatus.JOINED
        if (row?.status == RoomMemberStatus.BANNED) return JoinStatus.BANNED
        return if (hasOutstandingJoin(roomId, account, row?.removalNodeId)) JoinStatus.OUTSTANDING else JoinStatus.NONE
    }

    /**
     * Who to push a join of [roomId] to and ask for its parents: the [offer]'s candidates and the room's ACTIVE
     * members known here, without [local]. The inviter may be offline, so any of them may serve the history.
     */
    suspend fun candidates(offer: StoredSpaceOffer?, roomId: RoomId, local: AccountId): Set<AccountId> =
        (offer?.candidates.orEmpty() + roomRepository.membersOfRoom(roomId)).toSet() - local

    private suspend fun hasOutstandingJoin(roomId: RoomId, account: AccountId, removal: MessageId?): Boolean {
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
}
