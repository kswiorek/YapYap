package org.yapyap.orchestrator.sync

import kotlinx.coroutines.CoroutineScope
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

internal interface SyncCoordinator {
    fun start(scope: CoroutineScope)
    suspend fun stop()

    /**
     * A ping carried [tips] as the peer's chainable frontier for [roomId].
     * Every tip unknown locally gets its own pending sync (one row per missing ID);
     * the responder serves the tip plus its ancestry down to our known frontier.
     *
     * [senderAccount] is the pinger's account (null when their device is
     * unknown). For an unknown room it becomes the candidate (the pinger's
     * assertion that we are in the room — docs/room events.md §6); for a known
     * room it is appended to the re-triggered rows' candidates (insert-if-absent,
     * so the sender is always a candidate — universal accumulation). A known sender also
     * gets the room's declined syncs reopened for it, and the removal node re-pushed when
     * our fold says it was removed from the room (docs/room events.md §6).
     *
     * [candidates] are accounts known to hold the history (a joiner's inviter and the rooms' members):
     * they are added to every row this call files or re-triggers, insert-if-absent, like the sender, but
     * carry none of its reopen or re-push semantics.
     */
    suspend fun requestFrontierSync(
        roomId: RoomId,
        tips: List<MessageId>,
        senderAccount: AccountId? = null,
        candidates: Set<AccountId> = emptySet(),
    )

    /**
     * The local account joined [roomId] on [parents] it was handed (a space room's frontier from an offer or the
     * room here): nobody pushes a room's history to its joiner, so every missing parent gets its row asked at once
     * instead of after `syncGracePeriod`. [candidates] are the accounts known to hold the history, as in
     * [requestFrontierSync]. A parent that already has a row keeps its schedule.
     */
    suspend fun requestJoinSync(roomId: RoomId, parents: List<MessageId>, candidates: Set<AccountId>)

    /**
     * Membership refresh for [roomId]: appends the room's current ACTIVE
     * members (own devices included — they are valid sync candidates) to all
     * of its pending sync rows' candidates
     * (insert-if-absent). Driven by the folds' state-change flows plus a
     * boot sweep — candidates frozen at row-mint time would otherwise never
     * learn about later-added members (docs/room events.md §6). Append-only,
     * never replace: ping-sender and author candidates contributed by other
     * triggers survive.
     */
    suspend fun refreshCandidatesFor(roomId: RoomId)
}