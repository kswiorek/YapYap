package org.yapyap.orchestrator.dag

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType

/**
 * A room whose id comes from who is in it, so that every device of its members knows it before anything of it is
 * written. The first write mints its genesis ([DagEngine.ensureDerivedGenesis]). Its id and members always belong
 * together: each kind is made only from its accounts.
 */
internal sealed interface DerivedRoom {
    val roomId: RoomId
    val type: RoomType
    val members: Set<AccountId>

    /** The one `DIRECT` room of [pair] (docs/modules/friends/friends.md §3.1). */
    @ConsistentCopyVisibility
    data class Direct private constructor(override val roomId: RoomId, val pair: DirectPair) : DerivedRoom {
        override val type: RoomType get() = RoomType.DIRECT
        override val members: Set<AccountId> get() = setOf(pair.first, pair.second)

        companion object {
            suspend fun of(crypto: CryptoProvider, pair: DirectPair): Direct =
                Direct(RoomIds.directRoomId(crypto, pair.first, pair.second), pair)
        }
    }

    /** The `SELF` room of [account], for its notes and settings (docs/modules/self-room.md §2). */
    @ConsistentCopyVisibility
    data class Self private constructor(override val roomId: RoomId, val account: AccountId) : DerivedRoom {
        override val type: RoomType get() = RoomType.SELF
        override val members: Set<AccountId> get() = setOf(account)

        companion object {
            suspend fun of(crypto: CryptoProvider, account: AccountId): Self =
                Self(RoomIds.selfRoomId(crypto, account), account)
        }
    }
}

/**
 * The directory of the [DerivedRoom]s of the accounts this device knows, stored here or not. The engine's outsider
 * rule, the projector, messaging and the room service ask it.
 */
internal interface DerivedRooms {
    /**
     * The room with the id [roomId]: the DM of two known accounts, a known account's self room, or the local account's
     * own, which is found also while its account is not known here yet. Null for any other id.
     */
    suspend fun find(roomId: RoomId): DerivedRoom?

    /** The local account's DM with [other]; null for the local account itself. */
    suspend fun directWith(other: AccountId): DerivedRoom.Direct?

    /** The local account's self room. */
    suspend fun self(): DerivedRoom.Self
}

/**
 * Keeps the id of every pair of known accounts, n(n−1)/2 hashes, and of every self room, rebuilt when a lookup finds
 * the account set changed (one read of the account ids per lookup, so a newly folded account counts at once). An
 * account whose row is gone (a confirmed device's stand-in) takes its rooms with it; a removed account's row stays, and
 * so do its rooms.
 */
internal class DefaultDerivedRooms(
    private val identityReader: IdentityReader,
    private val localIdentity: LocalIdentity,
    private val crypto: CryptoProvider,
) : DerivedRooms {
    private val mutex = Mutex()
    private var accounts: Set<AccountId> = emptySet()
    private var rooms: Map<RoomId, DerivedRoom> = emptyMap()

    override suspend fun find(roomId: RoomId): DerivedRoom? = known()[roomId] ?: self().takeIf { it.roomId == roomId }

    override suspend fun directWith(other: AccountId): DerivedRoom.Direct? {
        val local = localIdentity.getLocalAccountId()
        return if (other == local) null else DerivedRoom.Direct.of(crypto, DirectPair(local, other))
    }

    override suspend fun self(): DerivedRoom.Self = DerivedRoom.Self.of(crypto, localIdentity.getLocalAccountId())

    private suspend fun known(): Map<RoomId, DerivedRoom> {
        val current = identityReader.getAllAccountIds()
        return mutex.withLock {
            if (current != accounts) {
                rooms = roomsOf(current.toList()).associateBy { it.roomId }
                accounts = current
            }
            rooms
        }
    }

    private suspend fun roomsOf(accounts: List<AccountId>): List<DerivedRoom> = buildList {
        for ((index, first) in accounts.withIndex()) {
            add(DerivedRoom.Self.of(crypto, first))
            for (second in accounts.subList(index + 1, accounts.size)) {
                add(DerivedRoom.Direct.of(crypto, DirectPair(first, second)))
            }
        }
    }
}
