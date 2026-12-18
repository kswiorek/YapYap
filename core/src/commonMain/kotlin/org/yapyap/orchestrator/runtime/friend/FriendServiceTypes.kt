package org.yapyap.orchestrator.runtime.friend

import org.yapyap.protocol.AccountId
import kotlin.time.Instant

/**
 * The local account's relations with the other `ACTIVE` accounts of the network (docs/friends/friends.md §4, §6.1).
 * An account removed from the network appears nowhere.
 *
 * @property incoming requests to the local account, by when each was sent. A request sent within the cooldown after
 * the local account declined that account's previous one is not listed, nor a request from an account it blocks.
 * @property rejected the local account's requests that were declined, by when it may ask again.
 */
public data class Relations(
    val friends: Set<AccountId>,
    val incoming: Map<AccountId, Instant>,
    val outgoing: Set<AccountId>,
    val rejected: Map<AccountId, Instant>,
    val blocked: Set<AccountId>,
) {
    public companion object {
        public val EMPTY: Relations = Relations(emptySet(), emptyMap(), emptySet(), emptyMap(), emptySet())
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

    /** The account declined the local account's last request, and the cooldown has not passed yet. */
    COOLDOWN,

    /** This device is not confirmed by the global chain yet, or the DM's history is incomplete. */
    NOT_READY,
}
