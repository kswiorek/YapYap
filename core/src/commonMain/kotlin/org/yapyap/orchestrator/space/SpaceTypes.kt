package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.SpaceId

/** A space as its control room's committed fold left it: the input of the desired state (§C.4). */
internal data class ControlView(
    val spaceId: SpaceId,
    val defaultRoleId: RoleId,
    /** The control room's member rows: owner, admins, members, invitees and bans. */
    val members: Map<AccountId, RoomMember>,
    /** The control room's settings: the space's join policy and archive. */
    val settings: RoomSettings,
    val catalog: SpaceCatalog,
) {
    val owner: AccountId? get() = ownerOf(members)
}

private fun ownerOf(members: Map<AccountId, RoomMember>): AccountId? =
    members.values.firstOrNull { it.role == RoomMemberRole.OWNER }?.accountId

/** One room as its committed fold left it. */
internal data class RoomView(
    val room: Room,
    val members: Map<AccountId, RoomMember>,
) {
    val roomId: RoomId get() = room.roomId
    val owner: AccountId? get() = ownerOf(members)
    fun isActiveAdmin(account: AccountId): Boolean =
        members[account]?.let { it.status == RoomMemberStatus.ACTIVE && it.role != RoomMemberRole.MEMBER } == true
}

/** What the space's policy wants for one account in one room; an account it wants out of the room has none. */
internal data class DesiredMember(
    /** `ACTIVE`, `INVITED` or `BANNED`. */
    val status: RoomMemberStatus,
    val admin: Boolean,
    val extraBits: Set<AccessBit>,
)

/** The state a linked room should be in, compiled from its space's control state. */
internal data class DesiredRoom(
    val members: Map<AccountId, DesiredMember>,
    val defaultBits: Set<AccessBit>,
    val joinPolicy: JoinPolicy,
    val archived: Boolean,
) {
    /** The accounts the space wants in [status] in the room, in the control room's member order. */
    fun accountsWith(status: RoomMemberStatus): List<AccountId> =
        members.filterValues { it.status == status }.keys.toList()
}

/**
 * One room event that brings a room toward its [DesiredRoom]. [narrowing] corrections are written
 * before widening ones within a room, so a room is never wider than its policy for longer than it
 * must be.
 */
internal sealed interface RoomCorrection {
    val narrowing: Boolean

    /** The member this correction changes; null for a room setting and for the local account's own join and leave. */
    val target: AccountId?

    data class Add(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = false
    }

    data class Invite(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = false
    }

    /** Removes an `ACTIVE` member or withdraws an invite. */
    data class Remove(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = true
    }

    data class Ban(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = true
    }

    data class Unban(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = false
    }

    data class GrantAdmin(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = false
    }

    data class RevokeAdmin(override val target: AccountId) : RoomCorrection {
        override val narrowing: Boolean get() = true
    }

    data class SetExtraBits(override val target: AccountId, val bits: Set<AccessBit>, override val narrowing: Boolean) :
        RoomCorrection

    data class SetDefaultBits(val bits: Set<AccessBit>, override val narrowing: Boolean) : RoomCorrection {
        override val target: AccountId? get() = null
    }

    data class SetJoinPolicy(val policy: JoinPolicy) : RoomCorrection {
        override val narrowing: Boolean get() = policy == JoinPolicy.CLOSED
        override val target: AccountId? get() = null
    }

    data class SetArchived(val archived: Boolean) : RoomCorrection {
        override val narrowing: Boolean get() = archived
        override val target: AccountId? get() = null
    }

    /** The local account's own join, pre-authorized by a room invite or an open join policy. */
    data object Join : RoomCorrection {
        override val narrowing: Boolean get() = false
        override val target: AccountId? get() = null
    }

    /** The local account's own leave; as the room's owner, a handover to [successor]. */
    data class Leave(val successor: AccountId?) : RoomCorrection {
        override val narrowing: Boolean get() = true
        override val target: AccountId? get() = null
    }
}
