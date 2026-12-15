package org.yapyap.orchestrator.space

import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.orchestrator.dag.SpaceIds
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.SpaceRepository
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** Reads a space's committed fold states into the views the desired state is computed from. */
internal class SpaceViewReader(
    private val roomRepository: RoomRepository,
    private val spaceRepository: SpaceRepository,
    private val crypto: CryptoProvider,
) {
    /** The control view of [spaceId], or null when no control room of that id is committed here. */
    suspend fun control(spaceId: SpaceId): ControlView? {
        val controlRoom = roomRepository.roomOf(spaceId.roomId)?.takeIf { it.type == RoomType.SPACE_CONTROL }
            ?: return null
        return ControlView(
            spaceId = spaceId,
            defaultRoleId = SpaceIds.defaultRoleId(crypto, spaceId),
            members = membersOf(spaceId.roomId),
            settings = controlRoom.settings,
            catalog = spaceRepository.catalogOf(spaceId),
        )
    }

    /** The rooms that belong to [control]'s space by the link rule (docs/spaces/spaces.md §C.1). */
    suspend fun linkedRooms(control: ControlView): List<RoomView> =
        SpaceDesiredState.linkedRooms(
            control,
            roomRepository.roomsOfSpace(control.spaceId).map { RoomView(it, membersOf(it.roomId)) },
        )

    /**
     * The [RoomPolicy] of [room]. A room that only claims a space in its genesis, with no committed control room,
     * catalog entry or matching owner, is not linked; the control view is loaded once for the whole answer.
     */
    suspend fun policyOf(room: Room): RoomPolicy =
        policyOf(room, room.spaceId?.takeIf { room.type != RoomType.SPACE_CONTROL }?.let { control(it) })

    /**
     * The [RoomPolicy] of [room] against the already loaded [control] of the space it claims (null when it claims
     * none or the control room is not committed here): a caller answering for many rooms loads each control view once.
     */
    suspend fun policyOf(room: Room, control: ControlView?): RoomPolicy {
        val isControlRoom = room.type == RoomType.SPACE_CONTROL
        val claimed = control?.takeIf { !isControlRoom && it.spaceId == room.spaceId }
        val isLinked = claimed != null &&
                SpaceDesiredState.linkedRooms(claimed, listOf(RoomView(room, membersOf(room.roomId)))).isNotEmpty()
        return RoomPolicy(
            isControlRoom = isControlRoom,
            isLinked = isLinked,
            isStandalone = !isControlRoom && !isLinked && (room.spaceId == null || claimed != null),
            holdsCalls = room.type in CALL_ROOM_TYPES && !(room.type == RoomType.TEXT_CHANNEL && isLinked),
        )
    }

    private suspend fun membersOf(roomId: RoomId) =
        roomRepository.memberStatusesOfRoom(roomId).associateBy { it.accountId }

    private companion object {
        val CALL_ROOM_TYPES = setOf(RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL)
    }
}
