package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.persistence.Rooms
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.time.Clock
import kotlin.time.Instant

/** One committed `room_members` row: the fold's member-at-some-point record. */
internal data class RoomMember(
    val accountId: AccountId,
    val role: RoomMemberRole,
    val status: RoomMemberStatus,
    /**
     * The READ boundary: the node that ended the account's read access (bounded sync serve +
     * ping-contradiction re-push). Always set on REMOVED, optional on BANNED and INVITED, null on
     * ACTIVE rows and on GLOBAL rows (no room-DAG removal exists there).
     */
    val removalNodeId: MessageId? = null,
    /** The effective access bits, `READ` included while ACTIVE; empty on every other status. */
    val accessBits: Set<AccessBit> = emptySet(),
    /** The control-room node the row's last access-relevant change cited, if any. */
    val causeNodeId: MessageId? = null,
    /** The member's `SetAccess` extra bits, part of [accessBits] while ACTIVE. */
    val extraBits: Set<AccessBit> = emptySet(),
)

/**
 * A room's fold-committed settings (docs/spaces/spaces.md §C.2): the bits every `ACTIVE` member holds
 * beyond `READ`, the join policy and the archive. [cause] is the control-room node the last applied
 * setting change cited (null when none did).
 */
internal data class RoomSettings(
    val defaultBits: Set<AccessBit>,
    val joinPolicy: JoinPolicy,
    val archived: Boolean,
    val cause: MessageId?,
) {
    companion object {
        /** Settings of a room whose genesis names none: today's standalone behaviour (pins stay admin-only). */
        val STANDALONE: RoomSettings = RoomSettings(
            defaultBits = setOf(AccessBit.WRITE, AccessBit.REACT),
            joinPolicy = JoinPolicy.CLOSED,
            archived = false,
            cause = null,
        )
    }
}

/** The base relation of a `DIRECT` room's pair (docs/friends/friends.md §4.2); a block is a member row, not a state. */
internal enum class RelationState {
    NONE,
    REQUESTED,
    FRIENDS,

    /** The requester's request was declined. */
    REJECTED,
}

/** One `room_relations` row: a `DIRECT` room's base relation as the room fold committed it. */
internal data class PairRelation(
    val state: RelationState,
    /** [RelationState.REQUESTED]: who asked; [RelationState.REJECTED]: whose request was declined; otherwise null. */
    val requester: AccountId?,
    /** While [RelationState.REQUESTED]: the request node's `createdAt`. */
    val requestedAt: Instant?,
    /**
     * When the requester's last request was declined: set while [RelationState.REJECTED], and kept through that
     * requester's next request, so the declining account can ignore one sent within the cooldown (§4.4).
     */
    val rejectedAt: Instant?,
    /** The node that last changed the relation; null while nothing has. */
    val cause: MessageId?,
) {
    companion object {
        val NONE: PairRelation = PairRelation(RelationState.NONE, null, null, null, null)
    }
}

/**
 * The local account's standing with [other] in their DM [roomId]: the pair's [relation], and whether the local account
 * blocks [other] (its row `REMOVED` by the block, docs/friends/friends.md §4.6).
 */
internal data class DirectStanding(
    val roomId: RoomId,
    val other: AccountId,
    val blocked: Boolean,
    val relation: PairRelation,
)

/** One `rooms` row: genesis-merged display state (provisional UNKNOWN until the fold commits). */
internal data class Room(
    val roomId: RoomId,
    /** The genesis claim of the space the room belongs to; the link rule is checked at read. */
    val spaceId: SpaceId?,
    val type: RoomType,
    val name: String,
    val settings: RoomSettings,
)

internal interface RoomRepository {
    /**
     * ACTIVE members of [roomId] (access read: sync gate, fan-out, sync
     * candidates). REMOVED rows never grant access — removal cuts sync from the
     * first committed REMOVED row (docs/room events.md §5).
     */
    suspend fun membersOfRoom(roomId: RoomId): List<AccountId>

    /**
     * Every member row the fold committed for [roomId], ACTIVE and REMOVED alike
     * (GUI read: member list, removal banner). A missing account means never-a-member
     * at fold position;
     * rows for accounts whose identity has not landed yet are absent until the
     * re-fold commits them (projection deferral, docs/room events.md §5).
     */
    suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember>

    /**
     * [memberStatusesOfRoom] for every room of [roomIds] in one read, keyed by room; a room with no rows is absent.
     * A caller listing many rooms reads once instead of once per room.
     */
    suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>>

    /**
     * The fold-committed row for [accountId] in [roomId], or null (never-member at
     * fold position, or not yet folded). The REMOVED leg of the sync-gate
     * trichotomy and the ping-contradiction re-push read this.
     */
    suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember?

    /** Rooms [peerId]'s account belongs to (drives which rooms we exchange frontiers about). */
    suspend fun roomsOfPeer(peerId: PeerId): List<RoomId>

    /** Rooms [accountId] is an ACTIVE member of, and the `DIRECT` rooms it is blocked in (a `REMOVED` row there). */
    suspend fun roomsOfAccount(accountId: AccountId): List<RoomId>
    suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String)

    /**
     * The global projector's row writer: upserts one GLOBAL member row, ACTIVE or REMOVED alike (rows are
     * retained on removal). Chat-room rows are written only by the room fold commit ([RoomFoldStore]); [removalNodeId] is null on
     * GLOBAL rows.
     */
    suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
        removalNodeId: MessageId? = null,
    )

    /**
     * GLOBAL-tier op (the global projector owns GLOBAL rows). Flips the row to
     * REMOVED and retains it — access readers filter ACTIVE, so removal still
     * cuts sync access; chat rows flip status via the room projector.
     */
    suspend fun removeMember(roomId: RoomId, accountId: AccountId)

    /** Chat room ids (GLOBAL excluded) — the room projector's boot + GLOBAL-commit sweep. */
    suspend fun allChatRoomIds(): List<RoomId>

    /** Every chat room's `rooms` row (GLOBAL excluded), in one read. */
    suspend fun allChatRooms(): List<Room>

    /** The [DirectStanding] of every DM of [local] held here, in one read. */
    suspend fun directStandings(local: AccountId): List<DirectStanding>

    /** The `rooms` row, or null when the room is unknown locally. */
    suspend fun roomOf(roomId: RoomId): Room?

    /** Rooms whose genesis names [spaceId] (the claim, before the link rule). */
    suspend fun roomsOfSpace(spaceId: SpaceId): List<Room>

    /** The ids of every committed `SPACE_CONTROL` room. */
    suspend fun controlRoomIds(): List<RoomId>
}

internal class DefaultRoomRepository(
    private val database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : RoomRepository {
    override suspend fun membersOfRoom(roomId: RoomId): List<AccountId> =
        withContext(dbDispatcher) {
            val members = database.roomQueries.selectAllMembersForRoom(roomId)
                .executeAsList()
                .map { it.account_id }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.ROOM_MEMBERS_QUERIED,
                message = "Fetched room members",
                fields = mapOf(
                    "roomId" to roomId,
                    "memberCount" to members.size,
                ),
            )
            members
        }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> =
        withContext(dbDispatcher) {
            database.roomQueries.selectMemberStatusesForRoom(roomId, ::roomMemberFrom).executeAsList()
        }

    override suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>> =
        withContext(dbDispatcher) {
            database.roomQueries.selectMemberRowsForRooms(roomIds) { roomId, accountId, role, status, removal, access, cause, extra ->
                roomId to roomMemberFrom(accountId, role, status, removal, access, cause, extra)
            }.executeAsList().groupBy({ it.first }, { it.second })
        }

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? =
        withContext(dbDispatcher) {
            database.roomQueries.selectMemberRow(roomId, accountId, ::roomMemberFrom).executeAsOneOrNull()
        }

    override suspend fun roomsOfPeer(peerId: PeerId): List<RoomId> =
        withContext(dbDispatcher) {
            database.roomQueries.selectRoomsOfPeer(peerId).executeAsList()
        }

    override suspend fun roomsOfAccount(accountId: AccountId): List<RoomId> =
        withContext(dbDispatcher) {
            database.roomQueries.selectRoomsOfAccount(accountId).executeAsList()
        }

    override suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String) {
        withContext(dbDispatcher) {
            database.roomQueries.ensureRoomExists(roomId, type, name)
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.ROOM_CREATED,
                message = "Ensured room row exists",
                fields = mapOf(
                    "roomId" to roomId,
                    "type" to type,
                ),
            )
        }
    }

    override suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?,
    ) {
        withContext(dbDispatcher) {
            database.roomQueries.insertRoomMember(roomId, accountId, role, status, removalNodeId, Clock.System.now())
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.ROOM_MEMBERS_QUERIED,
                message = "Upserted room member",
                fields = mapOf(
                    "roomId" to roomId,
                    "accountId" to accountId,
                    "role" to role,
                    "status" to status,
                ),
            )
        }
    }

    override suspend fun removeMember(roomId: RoomId, accountId: AccountId) {
        withContext(dbDispatcher) {
            database.roomQueries.removeRoomMember(roomId, accountId)
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.ROOM_MEMBERS_QUERIED,
                message = "Removed room member",
                fields = mapOf(
                    "roomId" to roomId,
                    "accountId" to accountId,
                ),
            )
        }
    }

    override suspend fun allChatRoomIds(): List<RoomId> =
        withContext(dbDispatcher) {
            database.roomQueries.selectAllChatRoomIds(RoomId.GLOBAL).executeAsList()
        }

    override suspend fun directStandings(local: AccountId): List<DirectStanding> =
        withContext(dbDispatcher) {
            database.roomQueries.selectDirectStandings(local).executeAsList().map { row ->
                DirectStanding(
                    roomId = row.room_id,
                    other = row.account_id,
                    blocked = row.status == RoomMemberStatus.REMOVED,
                    relation = row.state?.let {
                        PairRelation(
                            RelationState.valueOf(it),
                            row.requester_account_id,
                            row.requested_at,
                            row.rejected_at,
                            row.cause_node_id,
                        )
                    } ?: PairRelation.NONE,
                )
            }
        }

    override suspend fun allChatRooms(): List<Room> =
        withContext(dbDispatcher) {
            database.roomQueries.selectAllChatRooms(RoomId.GLOBAL).executeAsList().map(::roomFrom)
        }

    override suspend fun roomOf(roomId: RoomId): Room? =
        withContext(dbDispatcher) {
            database.roomQueries.selectRoomById(roomId)
                .executeAsOneOrNull()
                ?.let(::roomFrom)
        }

    /**
     * The room projector's room-row commit, on the calling database thread and joining the caller's transaction
     * ([RoomFoldStore] makes it one with the rest of the fold): merges the `rooms` row (targeted update, never
     * INSERT OR REPLACE, so local-only columns survive) with the genesis fields and [settings], upserts every
     * row of [members] (a row that already exists keeps its join time), deletes the member rows not in
     * [members], and replaces the room's non-`READ` access [boundaries] set-based.
     */
    fun commitFoldNow(
        roomId: RoomId,
        name: String,
        type: RoomType,
        spaceId: SpaceId?,
        settings: RoomSettings,
        members: Collection<RoomMember>,
        boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
        relation: PairRelation?,
    ) {
        require(boundaries.keys.none { it.second == AccessBit.READ }) { "READ boundaries live on the member row" }
        val queries = database.roomQueries
        val now = Clock.System.now()
        database.transaction {
            queries.ensureRoomExists(roomId, type, name)
            queries.updateRoomFromFold(
                name = name,
                type = type,
                spaceId = spaceId,
                defaultBits = AccessBit.maskOf(settings.defaultBits).toLong(),
                joinPolicy = settings.joinPolicy,
                archived = settings.archived,
                causeNodeId = settings.cause,
                roomId = roomId,
            )
            for (member in members) {
                queries.insertFoldMemberIfAbsent(roomId, member.accountId, member.role, member.status, now)
                queries.updateFoldMember(
                    roomId = roomId,
                    accountId = member.accountId,
                    role = member.role,
                    status = member.status,
                    removalNodeId = member.removalNodeId,
                    accessBits = AccessBit.maskOf(member.accessBits).toLong(),
                    extraBits = AccessBit.maskOf(member.extraBits).toLong(),
                    causeNodeId = member.causeNodeId,
                )
            }
            if (members.isEmpty()) {
                queries.deleteAllRoomMembers(roomId)
            } else {
                queries.deleteRoomMembersNotIn(roomId, members.map { it.accountId })
            }
            queries.deleteBoundariesOfRoom(roomId)
            for ((key, nodeId) in boundaries) {
                queries.insertBoundary(roomId, key.first, key.second.index.toLong(), nodeId)
            }
            if (relation == null) {
                queries.deleteRelation(roomId)
            } else {
                queries.upsertRelation(
                    roomId = roomId,
                    state = relation.state.name,
                    requesterAccountId = relation.requester,
                    requestedAt = relation.requestedAt,
                    rejectedAt = relation.rejectedAt,
                    causeNodeId = relation.cause,
                )
            }
        }
    }

    override suspend fun roomsOfSpace(spaceId: SpaceId): List<Room> =
        withContext(dbDispatcher) {
            database.roomQueries.selectRoomsOfSpace(spaceId).executeAsList().map(::roomFrom)
        }

    override suspend fun controlRoomIds(): List<RoomId> =
        withContext(dbDispatcher) {
            database.roomQueries.selectRoomIdsOfType(RoomType.SPACE_CONTROL).executeAsList()
        }

    private fun roomMemberFrom(
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?,
        accessBits: Long,
        causeNodeId: MessageId?,
        extraBits: Long,
    ): RoomMember = RoomMember(
        accountId, role, status, removalNodeId, AccessBit.setOf(accessBits.toInt()), causeNodeId,
        AccessBit.setOf(extraBits.toInt()),
    )

    private fun roomFrom(row: Rooms): Room = Room(
        roomId = row.room_id,
        spaceId = row.space_id,
        type = row.type,
        name = row.name,
        settings = RoomSettings(
            defaultBits = AccessBit.setOf(row.default_bits.toInt()),
            joinPolicy = row.join_policy,
            archived = row.archived,
            cause = row.settings_cause_node_id,
        ),
    )
}
