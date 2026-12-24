package org.yapyap.orchestrator.runtime.friend

import org.yapyap.protocol.AccountId
import kotlin.time.Instant

/**
 * The local account's relations with the other `ACTIVE` accounts of the network (docs/modules/friends/friends.md §4, §6.1).
 * An account removed from the network appears nowhere.
 *
 * @property incoming pending requests to the local account, by when each was sent; none from an account it blocks.
 * Whether one sent soon after a decline ([declined]) is shown yet is the GUI's call (§4.4).
 * @property rejected accounts that declined the local account's request since it last wrote to their DM, by when.
 * [FriendService.withdraw] dismisses one; a new request ends it too.
 * @property declined when the local account last declined each account's request.
 */
public data class Relations(
    val friends: Set<AccountId>,
    val incoming: Map<AccountId, Instant>,
    val outgoing: Set<AccountId>,
    val rejected: Map<AccountId, Instant>,
    val declined: Map<AccountId, Instant>,
    val blocked: Set<AccountId>,
) {
    public companion object {
        public val EMPTY: Relations =
            Relations(emptySet(), emptyMap(), emptySet(), emptyMap(), emptyMap(), emptySet())
    }
}

/** Why a [FriendService] action wrote nothing. */
public enum class FriendRefusal {
    /** The local account itself. */
    LOCAL_ACCOUNT,

    /** No such account on the network. */
    UNKNOWN_ACCOUNT,

    /** The account was removed from the network. */
    REMOVED_ACCOUNT,

    /** The action does not fit the current relation, such as withdrawing a request that was never sent. */
    NOT_APPLICABLE,

    /** This device is not confirmed by the global chain yet, or the DM's history is incomplete. */
    NOT_READY,
}
