package org.yapyap.gui.state

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType

/**
 * The conversation the local account already has with exactly [members] (docs/friends/friends.md §7.5), or null: for
 * one account its DM when there is something in it, else the standalone group room whose `ACTIVE` members are exactly
 * [members] and the local account, the one with the latest preview first.
 */
fun existingConversation(items: List<RoomListItem>, localId: AccountId?, members: Set<AccountId>): RoomId? {
    if (localId == null || members.isEmpty()) return null
    val standalone = items.filter { it.details.spaceId == null }
    if (members.size == 1) {
        val dm = standalone.firstOrNull {
            it.details.type == RoomType.DIRECT && it.details.directAccount == members.single() &&
                    (it.details.ownContent || it.details.othersContent)
        }
        if (dm != null) return dm.details.roomId
    }
    val wanted = members + localId
    return standalone
        .filter { it.details.type == RoomType.TEXT_CHANNEL || it.details.type == RoomType.VOICE_CHANNEL }
        .filter { item ->
            item.details.members.filter { it.status == RoomMemberStatus.ACTIVE }.map { it.accountId }.toSet() == wanted
        }
        .maxByOrNull { it.preview?.timestamp?.toEpochMilliseconds() ?: Long.MIN_VALUE }
        ?.details?.roomId
}
