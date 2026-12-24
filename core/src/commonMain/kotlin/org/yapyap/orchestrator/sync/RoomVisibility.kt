package org.yapyap.orchestrator.sync

import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType

/**
 * What one account may see of one room (docs/modules/room events.md §5): the whole room, its
 * member-era history up to and including its removal node, everything but a DM's block, or nothing.
 */
internal sealed interface VisibilityScope {
    /** ACTIVE member: every message in the room. */
    data object All : VisibilityScope

    /** REMOVED or BANNED member, or an INVITED former member: [removalNode] and its ancestors, nothing after. */
    data class UpTo(val removalNode: MessageId) : VisibilityScope

    /**
     * The blocked account of a `DIRECT` room (docs/modules/friends/friends.md §4.6): everything but [blockNode] and its
     * descendants. What it wrote after the block stays servable: it holds that anyway, and the block stays unseen.
     */
    data class Except(val blockNode: MessageId) : VisibilityScope

    /** Never a member (no row, or INVITED / BANNED without a boundary): nothing. */
    data object None : VisibilityScope
}

/**
 * Who may see a message: the one rule sync serving and the file serve gate share.
 * [scope] decides per room, so a walk over many messages (sync serving) asks once;
 * [isVisible] answers for one message (the file serve gate).
 */
internal interface RoomVisibility {
    /** What [account] may see of [roomId]. */
    suspend fun scope(roomId: RoomId, account: AccountId): VisibilityScope

    /** True when [account] may see [messageId]; false for unknown messages and non-members. */
    suspend fun isVisible(messageId: MessageId, account: AccountId): Boolean
}

internal class DefaultRoomVisibility(
    private val messages: MessageRepository,
    private val rooms: RoomRepository,
) : RoomVisibility {
    override suspend fun scope(roomId: RoomId, account: AccountId): VisibilityScope {
        val member = rooms.memberRowOf(roomId, account) ?: return VisibilityScope.None
        if (member.status == RoomMemberStatus.ACTIVE) return VisibilityScope.All
        val boundary = member.removalNodeId ?: return VisibilityScope.None
        // A DM's only removal is a block, which stays silent.
        val direct = rooms.roomOf(roomId)?.type == RoomType.DIRECT
        return if (direct) VisibilityScope.Except(boundary) else VisibilityScope.UpTo(boundary)
    }

    override suspend fun isVisible(messageId: MessageId, account: AccountId): Boolean {
        val stored = messages.findById(messageId) ?: return false
        return when (val scope = scope(stored.payload.roomId, account)) {
            VisibilityScope.All -> true
            is VisibilityScope.UpTo -> messages.isAncestorOrSelf(messageId, scope.removalNode)
            is VisibilityScope.Except -> !messages.isAncestorOrSelf(scope.blockNode, messageId)
            VisibilityScope.None -> false
        }
    }
}
