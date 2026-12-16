package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus

/**
 * What the manage dialog's Members section does to one account of the space. Each acts at once, not through the
 * dialog's draft: a membership change is not an edit of the space's settings that can be reset; it reaches the account
 * (and, for a ban or a kick, drops it from the rooms) the moment it is written.
 */
enum class MemberAction {
    KICK,
    BAN,
    UNBAN,
    GRANT_ADMIN,
    REVOKE_ADMIN,

    /** Sends an invited account its offer again. */
    RESEND_OFFER,

    /** Takes back an invitation. */
    WITHDRAW_INVITE;

    /** Whether the user is asked first: the two that remove someone from the space. */
    val needsConfirmation: Boolean get() = this == KICK || this == BAN
}

/** The actions the local account may offer on one `ACTIVE` member row; see [SpaceMemberRules.permissions]. */
data class MemberPermissions(
    val kick: Boolean,
    val ban: Boolean,
    val grantAdmin: Boolean,
    val revokeAdmin: Boolean,
) {
    val any: Boolean get() = kick || ban || grantAdmin || revokeAdmin

    companion object {
        val NONE = MemberPermissions(kick = false, ban = false, grantAdmin = false, revokeAdmin = false)
    }
}

/**
 * Who may do what to whom in the Members section, mirroring the core's own checks (`SpaceService`): only an admin or
 * the owner moderates; nobody acts on themselves (they leave instead) and nobody on the owner, whose place is
 * irrevocable. An admin acts on members and on other admins alike, as the core allows; only a member can be made admin
 * and only an admin lost it. Invitations, bans and unbans need the same admin authority.
 */
object SpaceMemberRules {
    /** Whether [role] may moderate: kick, ban, unban, grant or revoke admin, withdraw or resend an invitation. */
    fun canModerate(role: RoomMemberRole): Boolean = role == RoomMemberRole.OWNER || role == RoomMemberRole.ADMIN

    /** The actions [localRole] (the local account being [localId]) may offer on [member]; none unless it is `ACTIVE`. */
    fun permissions(localId: AccountId?, localRole: RoomMemberRole, member: SpaceMemberView): MemberPermissions {
        val actionable = canModerate(localRole) &&
                member.status == RoomMemberStatus.ACTIVE &&
                member.accountId != localId &&
                member.role != RoomMemberRole.OWNER
        if (!actionable) return MemberPermissions.NONE
        return MemberPermissions(
            kick = true,
            ban = true,
            grantAdmin = member.role == RoomMemberRole.MEMBER,
            revokeAdmin = member.role == RoomMemberRole.ADMIN,
        )
    }

    /**
     * The members who can take over a space the owner leaves: the other `ACTIVE` accounts, in the order of
     * [SpaceDetails.members]. Empty when the owner is alone, who must invite someone first (the core refuses a leave
     * without an `ACTIVE` successor).
     */
    fun successors(details: SpaceDetails): List<AccountId> =
        details.members.filter { it.status == RoomMemberStatus.ACTIVE && it.role != RoomMemberRole.OWNER }
            .map { it.accountId }
}
