package org.yapyap.orchestrator.runtime.friend

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.AccountId

/**
 * Friends and blocks (docs/modules/friends/friends.md §4, §6.1). Every action writes a `RelationSet` into the local account's
 * DM with the account, minting the DM first if nothing of it exists yet; the room fold judges it like every room event,
 * so a race degrades to a no-op write. Each action pre-checks against [relations] and refuses with a value.
 */
public interface FriendService {
    /** The local account's relations, refreshed on every relation, block and account change. */
    public val relations: StateFlow<Relations>

    /** Sends a friend request to [account], or accepts the one it sent. */
    public suspend fun request(account: AccountId): Outcome<FriendRefusal>

    /**
     * Withdraws the local account's pending request to [account], or dismisses [account]'s decline of it
     * ([Relations.rejected]); either way a none, synced to the account's other devices.
     */
    public suspend fun withdraw(account: AccountId): Outcome<FriendRefusal>

    /** Declines [account]'s pending request. */
    public suspend fun decline(account: AccountId): Outcome<FriendRefusal>

    /** Ends the friendship with [account]. */
    public suspend fun removeFriend(account: AccountId): Outcome<FriendRefusal>

    /**
     * Blocks [account], silently: the friendship or any request ends, nothing more of the local account's reaches it in
     * the DM and nothing of its shows, and it is not told (§4.6).
     */
    public suspend fun block(account: AccountId): Outcome<FriendRefusal>

    /** Lifts the local account's block of [account]. */
    public suspend fun unblock(account: AccountId): Outcome<FriendRefusal>
}
