package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType

/** What the menu of a room outside a space offers, in the order it lists them. */
enum class RoomMenuOption { PIN, UNPIN, MUTE, UNMUTE, ARCHIVE, UNARCHIVE, LEAVE }

/**
 * The options for [item] (docs/modules/self-room.md): only a room on the Main list is pinned, a blocked room raises
 * nothing and is not archived, and the account's own room is only pinned. Nothing on a [readOnly] device, and nothing for
 * a room of a space, which has a menu of its own.
 */
fun roomMenuOptions(item: RoomListItem, localId: AccountId?, readOnly: Boolean): List<RoomMenuOption> {
    if (readOnly || item.details.spaceId != null) return emptyList()
    val own = item.details.type == RoomType.SELF
    val blocked = item.placement == RoomPlacement.BLOCKED
    return buildList {
        if (item.placement == RoomPlacement.MAIN && !item.hidden) {
            add(if (item.pinned) RoomMenuOption.UNPIN else RoomMenuOption.PIN)
        }
        if (!own && !blocked) {
            add(if (item.muted) RoomMenuOption.UNMUTE else RoomMenuOption.MUTE)
            add(if (item.hidden) RoomMenuOption.UNARCHIVE else RoomMenuOption.ARCHIVE)
        }
        if (canLeave(item.details, localId)) add(RoomMenuOption.LEAVE)
    }
}

/** Whether the local account can leave the room: a group outside a space that it is still in. */
fun canLeave(details: RoomDetails, localId: AccountId?): Boolean =
    details.spaceId == null && isGroupRoom(details.type) &&
            details.members.any { it.accountId == localId && it.status == RoomMemberStatus.ACTIVE }

/** How many of the [archived] rooms have unread messages, those of muted rooms left out. */
fun unreadArchivedCount(archived: List<RoomListItem>): Int = archived.count { it.unread && !it.muted }
