package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoomTree
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** Which pane a room lives in: the space that links it, else Home. */
fun destinationOf(spaces: List<SpaceListItem>, roomId: RoomId): RailDestination =
    spaces.firstOrNull { space -> space.rooms.any { it.details.roomId == roomId } }
        ?.let { RailDestination.Space(it.details.spaceId) }
        ?: RailDestination.Home

/** The rooms of [space] in pane order (the room tree, archived rooms apart); hidden rooms only when [revealed]. */
fun visibleSpaceRooms(space: SpaceListItem, revealed: Boolean): List<RoomListItem> =
    SpaceRoomTree.of(space).visibleRooms(revealed)

/**
 * The room to show when [destination] opens: the room last shown there when it is still there, else for a space its
 * first visible text room. Null leaves the chat empty.
 */
fun roomToOpen(
    destination: RailDestination,
    spaces: List<SpaceListItem>,
    standalone: List<RoomListItem>,
    remembered: RoomId?,
): RoomId? = when (destination) {
    RailDestination.Home -> remembered?.takeIf { id -> standalone.any { it.openable && it.details.roomId == id } }
    RailDestination.Friends -> null
    is RailDestination.Space -> spaces.firstOrNull { it.details.spaceId == destination.spaceId }?.let { space ->
        remembered?.takeIf { id -> space.rooms.any { it.openable && it.details.roomId == id } }
            ?: visibleSpaceRooms(space, revealed = false)
                .firstOrNull { it.openable && it.details.type != RoomType.VOICE_CHANNEL }
                ?.details?.roomId
    }
}

/** The rooms keyboard navigation walks at [destination], in pane order. */
fun navigableRooms(
    destination: RailDestination,
    spaces: List<SpaceListItem>,
    standalone: List<RoomListItem>,
    revealed: Set<SpaceId>,
): List<RoomId> = when (destination) {
    RailDestination.Home -> standalone.map { it.details.roomId }
    RailDestination.Friends -> emptyList()
    is RailDestination.Space -> spaces.firstOrNull { it.details.spaceId == destination.spaceId }
        ?.let { space -> visibleSpaceRooms(space, destination.spaceId in revealed).map { it.details.roomId } }
        .orEmpty()
}
