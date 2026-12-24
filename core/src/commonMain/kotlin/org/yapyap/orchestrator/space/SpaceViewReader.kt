package org.yapyap.orchestrator.space

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** Reads a space's committed fold states into the views the desired state is computed from. */
internal class SpaceViewReader(
    private val roomRepository: RoomRepository,
    private val spaceRepository: SpaceRepository,
    private val crypto: CryptoProvider,
) {
    /** One entry per space known locally, a small bounded set, so it needs no eviction. */
    private val defaultRoleIds = HashMap<SpaceId, RoleId>()
    private val defaultRoleIdsLock = Mutex()

    /** The control view of [spaceId], or null when no control room of that id is committed here. */
    suspend fun control(spaceId: SpaceId): ControlView? {
        val controlRoom = roomRepository.roomOf(spaceId.roomId)?.takeIf { it.type == RoomType.SPACE_CONTROL }
            ?: return null
        return ControlView(
            spaceId = spaceId,
            defaultRoleId = defaultRoleIdOf(spaceId),
            members = membersByAccount(roomRepository.memberStatusesOfRoom(spaceId.roomId)),
            settings = controlRoom.settings,
            catalog = spaceRepository.catalogOf(spaceId),
        )
    }

    /** The rooms that belong to [control]'s space by the link rule (docs/modules/spaces/spaces.md §C.1). */
    suspend fun linkedRooms(control: ControlView): List<RoomView> {
        val rooms = roomRepository.roomsOfSpace(control.spaceId)
        val members = roomRepository.memberStatusesOfRooms(rooms.map { it.roomId })
        return SpaceDesiredState.linkedRooms(
            control,
            rooms.map { RoomView(it, membersByAccount(members[it.roomId].orEmpty())) },
        )
    }

    /**
     * The [RoomPolicy] of [room]. A room that only claims a space in its genesis, with no committed control room,
     * catalog entry or matching owner, is not linked; the control view is loaded once for the whole answer.
     */
    suspend fun policyOf(room: Room): RoomPolicy {
        val control = room.spaceId?.takeIf { room.type != RoomType.SPACE_CONTROL }?.let { control(it) }
        return policyOf(
            room,
            control,
            if (control == null) emptyList() else roomRepository.memberStatusesOfRoom(room.roomId)
        )
    }

    /**
     * The [RoomPolicy] of [room] against the already loaded [control] of the space it claims (null when it claims
     * none or the control room is not committed here) and the room's own [members] rows: a caller answering for many
     * rooms loads each control view once and the member rows of all its rooms in one read.
     */
    fun policyOf(room: Room, control: ControlView?, members: List<RoomMember>): RoomPolicy {
        val isControlRoom = room.type == RoomType.SPACE_CONTROL
        val claimed = control?.takeIf { !isControlRoom && it.spaceId == room.spaceId }
        val isLinked = claimed != null &&
                SpaceDesiredState.linkedRooms(claimed, listOf(RoomView(room, membersByAccount(members)))).isNotEmpty()
        return RoomPolicy(
            isControlRoom = isControlRoom,
            isLinked = isLinked,
            isStandalone = !isControlRoom && !isLinked && (room.spaceId == null || claimed != null),
            holdsCalls = room.type in CALL_ROOM_TYPES && !(room.type == RoomType.TEXT_CHANNEL && isLinked),
        )
    }

    /** A pure function of the space, hashed once per space for the life of the reader. */
    private suspend fun defaultRoleIdOf(spaceId: SpaceId): RoleId =
        defaultRoleIdsLock.withLock { defaultRoleIds.getOrPut(spaceId) { SpaceIds.defaultRoleId(crypto, spaceId) } }

    private fun membersByAccount(rows: List<RoomMember>): Map<AccountId, RoomMember> = rows.associateBy { it.accountId }

    private companion object {
        val CALL_ROOM_TYPES = setOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL, RoomType.DIRECT)
    }
}
