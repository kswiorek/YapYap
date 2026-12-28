package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType

/** Which list a room belongs to (docs/modules/friends/friends.md §5.2); every device of an account places a room alike. */
enum class RoomPlacement {
    /** The sidebar: notifies, rings and shows typing. */
    MAIN,

    /** The "Message requests" view: only its entry's count is raised; media loads on click. */
    OTHERS,

    /** The "Blocked" view: nothing is raised; media loads on click. */
    BLOCKED,

    /** A DM with nothing in it worth a row (a bare friend request): listed nowhere. */
    HIDDEN,
}

/**
 * Where [details] belongs, first matching rule of friends.md §5.2. Space rooms, rooms of any other kind and rooms the
 * local account is not an `ACTIVE` member of keep today's behaviour: [RoomPlacement.MAIN].
 */
fun placementOf(details: RoomDetails, relations: Relations, localId: AccountId?): RoomPlacement {
    val localActive = details.members.any { it.accountId == localId && it.status == RoomMemberStatus.ACTIVE }
    if (details.spaceId != null || !localActive) return RoomPlacement.MAIN
    return when (details.type) {
        RoomType.DIRECT -> directPlacement(details, relations)
        RoomType.TEXT_CHANNEL, RoomType.VOICE_CHANNEL -> groupPlacement(details, relations, localId)
        RoomType.SELF, RoomType.GLOBAL_CONTROL, RoomType.SPACE_CONTROL, RoomType.UNKNOWN, RoomType.UNSUPPORTED -> RoomPlacement.MAIN
    }
}

/** Whether [type] is a group chat room (text or voice channel): the one rule for a group against a direct conversation. */
fun isGroupRoom(type: RoomType): Boolean = type == RoomType.TEXT_CHANNEL || type == RoomType.VOICE_CHANNEL

private fun directPlacement(details: RoomDetails, relations: Relations): RoomPlacement {
    val other = details.directAccount ?: return RoomPlacement.MAIN
    return when {
        other in relations.blocked -> RoomPlacement.BLOCKED
        other in relations.friends || details.ownContent -> RoomPlacement.MAIN
        details.othersContent -> RoomPlacement.OTHERS
        else -> RoomPlacement.HIDDEN
    }
}

private fun groupPlacement(details: RoomDetails, relations: Relations, localId: AccountId?): RoomPlacement {
    val others = details.members.filter { it.status == RoomMemberStatus.ACTIVE && it.accountId != localId }
    return when {
        others.any { it.accountId in relations.blocked } -> RoomPlacement.BLOCKED
        others.any { it.accountId in relations.friends } || details.ownContent || details.ownStart -> RoomPlacement.MAIN
        else -> RoomPlacement.OTHERS
    }
}

/** The standalone rooms of [items] that [placement] lists; a room of a space is always on Main, in its space. */
fun listedIn(items: List<RoomListItem>, placement: RoomPlacement): List<RoomListItem> =
    items.filter { it.details.spaceId == null && it.placement == placement }

/**
 * The rooms of [ringing] that ring, in their order: only a room on Main does (docs/modules/friends/friends.md §5.3). A room
 * the list does not know rings nothing; the call stays visible inside the room.
 */
fun ringableRooms(ringing: Collection<RoomId>, items: List<RoomListItem>): List<RoomId> {
    val main = items.filter { it.placement == RoomPlacement.MAIN }.map { it.details.roomId }.toSet()
    return ringing.filter { it in main }
}

/**
 * The one room of [ringing] whose call rings on this device, null for none; the others ring once it is answered or
 * declined, like in Discord. [answered] is the call the user is joining, silent already. Calls ring here while [ringsHere], and never for a read-only device, which cannot answer.
 */
fun roomRingingHere(
    ringing: Collection<RoomId>,
    answered: RoomId?,
    items: List<RoomListItem>,
    ringsHere: Boolean,
    local: AccountView?,
): RoomId? = if (ringsHere && !isReadOnly(local)) ringableRooms(ringing.filter { it != answered }, items).firstOrNull() else null
