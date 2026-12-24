package org.yapyap.orchestrator.dag

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId

/**
 * The pair directory (docs/modules/friends/friends.md §3.2): which room ids are the `DIRECT` room of a pair of known accounts,
 * and of which pair, before any row or genesis of the room is stored. The engine's outsider rule, messaging and the
 * room service ask it.
 */
internal interface DirectRooms {
    /** The pair whose `DIRECT` room [roomId] is, or null when it is no pair of accounts this device knows. */
    suspend fun pairOf(roomId: RoomId): DirectPair?

    /** The local account's `DIRECT` room with [other], stored or not; null for the local account itself. */
    // TODO: [Self room] the local account's own room would be directRoomId(local, local).
    suspend fun roomWith(other: AccountId): RoomId?
}

/**
 * Keeps the id of every pair of known accounts, n(n−1)/2 hashes, rebuilt when a lookup finds the account set changed
 * (one read of the account ids per lookup, so a newly folded account counts at once). An account whose row is gone
 * (a confirmed device's stand-in) takes its pairs with it; a removed account's row stays, and so do its pairs.
 */
internal class DefaultDirectRooms(
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val crypto: CryptoProvider,
) : DirectRooms {
    private val mutex = Mutex()
    private var accounts: Set<AccountId> = emptySet()
    private var pairs: Map<RoomId, DirectPair> = emptyMap()

    override suspend fun pairOf(roomId: RoomId): DirectPair? {
        val current = identityReader.getAllAccountIds()
        return mutex.withLock {
            if (current != accounts) {
                val list = current.toList()
                pairs = buildMap {
                    for ((index, first) in list.withIndex()) {
                        for (second in list.subList(index + 1, list.size)) {
                            put(RoomIds.directRoomId(crypto, first, second), DirectPair(first, second))
                        }
                    }
                }
                accounts = current
            }
            pairs[roomId]
        }
    }

    override suspend fun roomWith(other: AccountId): RoomId? {
        val local = localIdentity.getLocalAccountId()
        return if (other == local) null else RoomIds.directRoomId(crypto, local, other)
    }
}
