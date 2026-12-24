package org.yapyap.orchestrator.space

import org.yapyap.orchestrator.store.Room
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus

/**
 * The space's policy compiled into room state (docs/modules/spaces/spaces.md §C.1 link rule, §C.4): pure
 * functions of committed fold states. Honest devices holding the same control state compute the
 * same desired state, which is what makes the reconcilers converge (§C.5).
 */
internal object SpaceDesiredState {

    /**
     * The rooms of [rooms] that belong to the space: the genesis names it, its catalog lists the room
     * with the genesis type, and the room's owner is the space owner — or an account that handed the
     * space over and has not handed the room over yet (pending handover, §C.6). Anything else is a
     * broken link: not shown, not reconciled.
     */
    fun linkedRooms(control: ControlView, rooms: Collection<RoomView>): List<RoomView> {
        val spaceOwner = control.owner ?: return emptyList()
        return rooms.filter { view ->
            val roomOwner = view.owner
            view.room.spaceId == control.spaceId &&
                    control.catalog.links[view.roomId] == view.room.type &&
                    roomOwner != null &&
                    (roomOwner == spaceOwner || roomOwner in control.catalog.formerOwners)
        }
    }

    /**
     * The desired state of the linked [room]: per account, banned in the space → banned; an
     * `ACTIVE` admin or the owner → `ACTIVE` room admin; `ACTIVE` with `READ` through the default
     * role or any custom role it holds → `ACTIVE` member, its extra bits the union of its custom roles' bits on
     * the room within the grantable ones; `INVITED` with the default role reading the room → `INVITED`
     * (invitees hold no custom roles); otherwise out. Settings: the default role's bits
     * without `READ`, open iff the space is open and the default role reads the room, archived by
     * the room's intent or the space archive.
     */
    fun desiredRoom(control: ControlView, room: Room): DesiredRoom {
        val roomId = room.roomId
        return desiredRoom(
            control,
            accessOf = { role -> control.catalog.access[roomId to role].orEmpty() },
            archivedIntent = roomId in control.catalog.archivedRooms,
        )
    }

    /**
     * The desired state of a room about to be created: only the default role has access to it, [defaultRoleBits],
     * and no archive intent exists yet. The room's genesis is this state's `ACTIVE` members, bans and settings.
     */
    fun desiredNewRoom(control: ControlView, defaultRoleBits: Set<AccessBit>): DesiredRoom =
        desiredRoom(
            control,
            accessOf = { role -> if (role == control.defaultRoleId) defaultRoleBits else emptySet() },
            archivedIntent = false,
        )

    private fun desiredRoom(
        control: ControlView,
        accessOf: (RoleId) -> Set<AccessBit>,
        archivedIntent: Boolean,
    ): DesiredRoom {
        val defaultAccess = accessOf(control.defaultRoleId)
        val defaultReads = AccessBit.READ in defaultAccess
        val members = LinkedHashMap<AccountId, DesiredMember>()
        for ((account, row) in control.members) {
            val desired = when (row.status) {
                RoomMemberStatus.BANNED -> DesiredMember(RoomMemberStatus.BANNED, admin = false, extraBits = emptySet())
                RoomMemberStatus.ACTIVE -> when {
                    row.role != RoomMemberRole.MEMBER ->
                        DesiredMember(RoomMemberStatus.ACTIVE, admin = true, extraBits = emptySet())

                    else -> {
                        val held = control.catalog.assignments[account].orEmpty()
                        val roleBits = held.flatMapTo(HashSet()) { accessOf(it) }
                        if (defaultReads || AccessBit.READ in roleBits) {
                            DesiredMember(
                                RoomMemberStatus.ACTIVE,
                                admin = false,
                                extraBits = roleBits intersect AccessBit.GRANTABLE
                            )
                        } else {
                            null
                        }
                    }
                }

                RoomMemberStatus.INVITED ->
                    if (defaultReads) DesiredMember(
                        RoomMemberStatus.INVITED,
                        admin = false,
                        extraBits = emptySet()
                    ) else null

                RoomMemberStatus.REMOVED -> null
            }
            if (desired != null) members[account] = desired
        }
        val spaceOpen = control.settings.joinPolicy == JoinPolicy.OPEN
        return DesiredRoom(
            members = members,
            defaultBits = defaultAccess intersect AccessBit.GRANTABLE,
            joinPolicy = if (spaceOpen && defaultReads) JoinPolicy.OPEN else JoinPolicy.CLOSED,
            archived = archivedIntent || control.settings.archived,
        )
    }

    /**
     * The room events that bring [actual] to [desired], filtered by what [local] may author: a room
     * admin gets every correction; anyone else only its own join (pre-authorized by an invite or an
     * open policy in the room) and its own leave once it is out of the space ([localInSpace] false).
     * Narrowings come first. The room's owner is never removed or banned here: as a former space
     * owner it hands the room over through its own leave to the space owner, who need not be in the room (only
     * not banned there); the new owner's reconciler then re-adds it if it is still a space member.
     */
    fun corrections(
        desired: DesiredRoom,
        actual: RoomView,
        local: AccountId,
        localInSpace: Boolean,
        spaceOwner: AccountId,
    ): List<RoomCorrection> {
        val result = ArrayList<RoomCorrection>()
        if (actual.isActiveAdmin(local)) {
            // Out of the space, the local account's own row is its leave's business, not an admin correction.
            adminCorrections(desired, actual, skip = local.takeUnless { localInSpace }, result)
        }
        memberCorrections(desired, actual, local, localInSpace, spaceOwner, result)
        return result.sortedByDescending { it.narrowing }
    }

    private fun adminCorrections(
        desired: DesiredRoom,
        actual: RoomView,
        skip: AccountId?,
        result: MutableList<RoomCorrection>,
    ) {
        val roomOwner = actual.owner
        for (account in actual.members.keys + desired.members.keys) {
            if (account == roomOwner || account == skip) continue
            val row = actual.members[account]
            val want = desired.members[account]
            when (want?.status) {
                RoomMemberStatus.BANNED -> if (row?.status != RoomMemberStatus.BANNED) result += RoomCorrection.Ban(
                    account
                )

                RoomMemberStatus.INVITED -> when (row?.status) {
                    null, RoomMemberStatus.REMOVED -> result += RoomCorrection.Invite(account)
                    RoomMemberStatus.BANNED -> result += RoomCorrection.Unban(account)
                    // In the room without having joined the space (§C.9 residual): out until it joins.
                    RoomMemberStatus.ACTIVE -> result += RoomCorrection.Remove(account)
                    RoomMemberStatus.INVITED -> Unit
                }

                RoomMemberStatus.ACTIVE -> when (row?.status) {
                    null, RoomMemberStatus.REMOVED, RoomMemberStatus.INVITED -> result += RoomCorrection.Add(account)
                    RoomMemberStatus.BANNED -> result += RoomCorrection.Unban(account)
                    RoomMemberStatus.ACTIVE -> {
                        val isAdmin = row.role != RoomMemberRole.MEMBER
                        if (want.admin && !isAdmin) result += RoomCorrection.GrantAdmin(account)
                        if (!want.admin && isAdmin) result += RoomCorrection.RevokeAdmin(account)
                        if (row.extraBits != want.extraBits) {
                            result += RoomCorrection.SetExtraBits(
                                account,
                                want.extraBits,
                                narrowing = !want.extraBits.containsAll(row.extraBits),
                            )
                        }
                    }
                }

                RoomMemberStatus.REMOVED, null -> when (row?.status) {
                    RoomMemberStatus.ACTIVE, RoomMemberStatus.INVITED -> result += RoomCorrection.Remove(account)
                    RoomMemberStatus.BANNED -> result += RoomCorrection.Unban(account)
                    RoomMemberStatus.REMOVED, null -> Unit
                }
            }
        }
        val settings = actual.room.settings
        if (settings.defaultBits != desired.defaultBits) {
            result += RoomCorrection.SetDefaultBits(
                desired.defaultBits,
                narrowing = !desired.defaultBits.containsAll(settings.defaultBits),
            )
        }
        if (settings.joinPolicy != desired.joinPolicy) result += RoomCorrection.SetJoinPolicy(desired.joinPolicy)
        if (settings.archived != desired.archived) result += RoomCorrection.SetArchived(desired.archived)
    }

    private fun memberCorrections(
        desired: DesiredRoom,
        actual: RoomView,
        local: AccountId,
        localInSpace: Boolean,
        spaceOwner: AccountId,
        result: MutableList<RoomCorrection>,
    ) {
        val row = actual.members[local]
        if (row?.status == RoomMemberStatus.ACTIVE && row.role == RoomMemberRole.OWNER && local != spaceOwner) {
            // The room belongs to the space owner: the handover backs up the one the leave wrote, whether or not the
            // local account is still a space member (an admin of the new owner re-adds it as an ordinary member).
            if (actual.members[spaceOwner]?.status != RoomMemberStatus.BANNED) {
                result += RoomCorrection.Leave(spaceOwner)
            }
            return
        }
        if (!localInSpace) {
            if (row?.status == RoomMemberStatus.ACTIVE) result += RoomCorrection.Leave(null)
            return
        }
        if (desired.members[local]?.status != RoomMemberStatus.ACTIVE) return
        val preAuthorized = row?.status == RoomMemberStatus.INVITED ||
                (row?.status != RoomMemberStatus.BANNED && actual.room.settings.joinPolicy == JoinPolicy.OPEN)
        if (row?.status != RoomMemberStatus.ACTIVE && preAuthorized) result += RoomCorrection.Join
    }
}
