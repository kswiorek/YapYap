package org.yapyap.gui.screens.shell

import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoomItem
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

/** The two default sections of a space pane; metadata categories replace them later. */
enum class RoomSection { Text, Voice }

/** Which pane a room lives in: the space that links it, else Home. */
fun destinationOf(spaces: List<SpaceListItem>, roomId: RoomId): RailDestination =
    spaces.firstOrNull { space -> space.rooms.any { it.item.details.roomId == roomId } }
        ?.let { RailDestination.Space(it.details.spaceId) }
        ?: RailDestination.Home

fun sectionOf(type: RoomType): RoomSection = if (type == RoomType.VOICE_CHANNEL) RoomSection.Voice else RoomSection.Text

/** The rooms of [space] listed under [section], in core order. */
fun sectionRooms(space: SpaceListItem, section: RoomSection): List<SpaceRoomItem> =
    space.rooms.filter { sectionOf(it.item.details.type) == section }

/** The rooms of [space] in pane order, text before voice; hidden rooms only when [revealed]. */
fun visibleSpaceRooms(space: SpaceListItem, revealed: Boolean): List<SpaceRoomItem> =
    RoomSection.entries.flatMap { section -> sectionRooms(space, section) }.filter { revealed || !it.hidden }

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
        remembered?.takeIf { id -> space.rooms.any { it.item.openable && it.item.details.roomId == id } }
            ?: visibleSpaceRooms(space, revealed = false)
                .firstOrNull { it.item.openable && sectionOf(it.item.details.type) == RoomSection.Text }
                ?.item?.details?.roomId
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
        ?.let { space -> visibleSpaceRooms(space, destination.spaceId in revealed).map { it.item.details.roomId } }
        .orEmpty()
}
