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
     * True when [room] belongs to a space by the link rule. A room that only claims a space in its genesis, with no
     * committed control room, catalog entry or matching owner, is standalone.
     */
    suspend fun isLinked(room: Room): Boolean {
        val spaceId = room.spaceId ?: return false
        val control = control(spaceId) ?: return false
        return SpaceDesiredState.linkedRooms(control, listOf(RoomView(room, membersOf(room.roomId)))).isNotEmpty()
    }

    private suspend fun membersOf(roomId: RoomId) =
        roomRepository.memberStatusesOfRoom(roomId).associateBy { it.accountId }
}
