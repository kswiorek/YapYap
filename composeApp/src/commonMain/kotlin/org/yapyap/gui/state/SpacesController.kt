package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.CreateResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceEventRefusal
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.refusal_profile_image_unreadable
import yapyap.composeapp.generated.resources.space_create_failed
import yapyap.composeapp.generated.resources.space_invite_failed
import yapyap.composeapp.generated.resources.space_invite_sent
import yapyap.composeapp.generated.resources.space_leave_failed
import yapyap.composeapp.generated.resources.space_member_failed
import yapyap.composeapp.generated.resources.space_member_resent
import yapyap.composeapp.generated.resources.space_offer_accept_failed
import yapyap.composeapp.generated.resources.space_offer_accepted
import yapyap.composeapp.generated.resources.space_offer_dismiss_failed
import yapyap.composeapp.generated.resources.space_role_failed
import yapyap.composeapp.generated.resources.space_room_create_failed
import yapyap.composeapp.generated.resources.space_room_update_failed
import yapyap.composeapp.generated.resources.space_update_failed
import kotlin.uuid.Uuid

/** A space and the rooms of it the local account is in, in the space's order, as rows of the unified room list. */
data class SpaceListItem(
    val details: SpaceDetails,
    val rooms: List<RoomListItem>,
) {
    /** Whether the local account may create rooms here. */
    val canCreateRooms: Boolean
        get() = details.localRole == RoomMemberRole.OWNER || details.localRole == RoomMemberRole.ADMIN

    /** Admins invite; any member of an open space shares an offer. An archived space still invites (spaces.md §C.6). */
    val canInvite: Boolean
        get() = canCreateRooms || details.joinPolicy == JoinPolicy.OPEN

    /**
     * Who the local account may invite, from [accounts]: never itself, a member or a banned account. An admin may
     * re-invite an account already invited (its offer is sent again); a member sharing an offer may not.
     */
    fun inviteCandidates(accounts: List<AccountView>, localId: AccountId?): List<AccountView> {
        val statuses = details.members.associate { it.accountId to it.status }
        val excluded = if (canCreateRooms) ADMIN_EXCLUDED else SHARE_EXCLUDED
        return accounts.filter { it.accountId != localId && statuses[it.accountId] !in excluded }
    }

    private companion object {
        val ADMIN_EXCLUDED = setOf(RoomMemberStatus.ACTIVE, RoomMemberStatus.BANNED)
        val SHARE_EXCLUDED = ADMIN_EXCLUDED + RoomMemberStatus.INVITED
    }
}

/**
 * The spaces of the sidebar: each with the rows of [rooms] (the unified room list) that belong to it, the pending
 * offers, and the create flows. Space rooms are muted or hidden locally, never left. Every outcome that fails ends
 * in a toast through [notify]; refusals show their [RefusalText], infrastructure failures a fixed message.
 */
class SpacesController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
    private val prefs: UiPreferencesController,
    rooms: StateFlow<List<RoomListItem>>,
    private val pickImage: suspend () -> LocalFile?,
    private val prepareImage: suspend (LocalFile, ProfileImageKind) -> PickedFile?,
    private val discardImage: (PickedFile) -> Unit,
    private val notify: (String, ToastKind) -> Unit,
) {
    /** The spaces in core order; a change in the rooms re-groups the rows already built, it reads nothing. */
    val spaces: StateFlow<List<SpaceListItem>> = combine(runtime.spaces.spaces, rooms) { details, items ->
        val bySpace = items.filter { it.details.spaceId != null }.groupBy { it.details.spaceId }
        details.map { space ->
            val listed = bySpace[space.spaceId].orEmpty().associateBy { it.details.roomId }
            SpaceListItem(space, space.rooms.mapNotNull { listed[it.roomId] })
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** The rail's order and folders: the saved arrangement reconciled with the spaces that exist now, in core order. */
    val rail: StateFlow<SpaceRail> = combine(spaces, prefs.prefs) { items, p ->
        p.spaceRail.reconcile(railKeys(items))
    }.stateIn(scope, SharingStarted.Eagerly, SpaceRail())

    /** Invitations not yet answered, oldest first; the core drops them after their lifetime. */
    val offers: StateFlow<List<SpaceOfferView>> get() = runtime.spaces.offers

    /**
     * True while a space the local account handed over (its owner's leave) is not yet known to another account:
     * the handover is in progress and YapYap must stay open. The space is no longer in [spaces] by then.
     */
    val handingOver: StateFlow<Boolean> = runtime.spaces.handovers.map { it.isNotEmpty() }
        .stateIn(scope, SharingStarted.Eagerly, runtime.spaces.handovers.value.isNotEmpty())

    private val _busy = MutableStateFlow(false)

    /**
     * True while one of the space calls (create, offer, invite, save) runs; a second one is dropped, so the buttons that
     * start them are disabled meanwhile.
     */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    /** Creates a space named [name]; [onCreated] gets its id. */
    fun createSpace(name: String, onCreated: (SpaceId) -> Unit) = exclusive {
        create(Res.string.space_create_failed) { runtime.spaces.createSpace(name) }?.let(onCreated)
    }

    /** Creates a room in [spaceId] whose default role holds [defaultRoleBits]; [onCreated] gets its id. */
    fun createRoom(
        spaceId: SpaceId,
        name: String,
        type: RoomType,
        defaultRoleBits: Set<AccessBit>,
        onCreated: (RoomId) -> Unit,
    ) = exclusive {
        create(Res.string.space_room_create_failed) {
            runtime.spaces.createRoom(spaceId, name, type, defaultRoleBits)
        }?.let(onCreated)
    }

    /** Accepts the offer; one already being joined is left alone, and the guard drops a second call while one runs. */
    fun acceptOffer(offer: SpaceOfferView) = exclusive {
        if (offer.joining) return@exclusive
        val outcome = runGuarded { runtime.spaces.acceptOffer(offer.spaceId, offer.inviter) }.getOrElse {
            notifyFailure(Res.string.space_offer_accept_failed)
            return@exclusive
        }
        when (outcome) {
            Outcome.Published -> notify(getString(Res.string.space_offer_accepted), ToastKind.Success)

            is Outcome.Refused -> notify(RefusalText.space(outcome.reason), ToastKind.Error)
        }
    }

    fun dismissOffer(offer: SpaceOfferView) = exclusive {
        runGuarded { runtime.spaces.dismissOffer(offer.spaceId, offer.inviter) }
            .onFailure { notifyFailure(Res.string.space_offer_dismiss_failed) }
    }

    /**
     * Invites [targets] to [space]: an admin's invite, else an offer shared in an open space. Each target is its own
     * call; the sent ones are counted in one toast and each refusal gets its own.
     */
    fun invite(space: SpaceListItem, targets: Set<AccountId>, onDone: () -> Unit) = exclusive {
        val spaceId = space.details.spaceId
        var sent = 0
        for (target in targets) {
            val outcome = runGuarded {
                if (space.canCreateRooms) runtime.spaces.invite(spaceId, target) else runtime.spaces.shareOffer(
                    spaceId,
                    target
                )
            }.getOrElse {
                notifyFailure(Res.string.space_invite_failed)
                continue
            }
            when (outcome) {
                Outcome.Published -> sent++

                is Outcome.Refused -> notify(RefusalText.space(outcome.reason), ToastKind.Error)
            }
        }
        if (sent > 0) notify(getPluralString(Res.plurals.space_invite_sent, sent, sent), ToastKind.Success)
        onDone()
    }

    /**
     * Lets the user pick an image and hands [onChosen] a copy prepared for [kind]; an image that cannot be read ends
     * in a toast. The caller owns the prepared file: it is [discardImages]d unless a save takes it.
     */
    fun chooseImage(kind: ProfileImageKind, onChosen: (PickedFile) -> Unit) {
        scope.launch {
            val picked = runGuarded { pickImage() }.getOrNull() ?: return@launch
            val prepared = runGuarded { prepareImage(picked, kind) }.getOrNull()
            if (prepared == null) {
                notifyFailure(Res.string.refusal_profile_image_unreadable)
            } else {
                onChosen(prepared)
            }
        }
    }

    /** Deletes the prepared files of the pictures in [changes] that replace one; call when they are not going to be saved. */
    fun discardImages(changes: Collection<ProfileImageChange>) {
        changes.forEach { if (it is ProfileImageChange.Replace) discardImage(it.file) }
    }

    /**
     * Writes what [draft] changed from its baseline, in this order: the space's name and description, its join policy, its pictures, the new roles
     * (each with all its metadata in one call), the metadata of the changed roles, the changed access bits, the
     * assignments and removals, the deleted roles. [onSaved] runs once everything is published. The first refusal or
     * failure stops the save with a toast and hands [onStopped] the draft rebased on what was written
     * ([SpaceDraft.rebased]), so saving it again writes only the rest. Nothing is written when nothing changed.
     */
    fun saveSpace(draft: SpaceDraft, onSaved: () -> Unit, onStopped: (SpaceDraft) -> Unit) = exclusive {
        val progress = SaveProgress()
        if (writeDiff(draft.baseline.spaceId, draft.diff(), progress)) {
            onSaved()
        } else {
            onStopped(draft.rebased(progress.written(), progress.createdIds))
        }
    }

    /** Writes [diff], recording each write that went through in [progress]; false when a write stopped it. */
    private suspend fun writeDiff(spaceId: SpaceId, diff: SpaceDiff, progress: SaveProgress): Boolean {
        val service = runtime.spaces
        if (diff.space.isNotEmpty()) {
            if (!publish(Res.string.space_update_failed) { service.setSpaceMetadata(spaceId, diff.space) }) return false
            progress.space = diff.space
        }
        diff.joinPolicy?.let { policy ->
            if (!publish(Res.string.space_update_failed) { service.setJoinPolicy(spaceId, policy) }) return false
            progress.joinPolicy = policy
        }
        if (diff.media.isNotEmpty()) {
            if (!publish(Res.string.space_update_failed) { service.setSpaceMedia(spaceId, diff.media) }) return false
            progress.media = diff.media
        }
        for (creation in diff.created) {
            val roleId = create(Res.string.space_role_failed) { service.createRole(spaceId, creation.fields) }
                ?: return false
            progress.createdIds[creation.roleId] = roleId
            progress.created += creation
        }
        for (update in diff.updated) {
            if (!publish(Res.string.space_role_failed) {
                    service.setRoleMetadata(
                        spaceId,
                        update.roleId,
                        update.fields
                    )
                }) {
                return false
            }
            progress.updated += update
        }
        for (change in diff.access) {
            if (!publish(Res.string.space_role_failed) {
                    service.setRoleAccess(spaceId, change.roomId, progress.real(change.roleId), change.bits)
                }
            ) return false
            progress.access += change
        }
        for (holding in diff.assigned) {
            if (!publish(Res.string.space_role_failed) {
                    service.assignRole(spaceId, holding.accountId, progress.real(holding.roleId))
                }
            ) return false
            progress.assigned += holding
        }
        for (holding in diff.unassigned) {
            if (!publish(Res.string.space_role_failed) {
                    service.unassignRole(spaceId, holding.accountId, holding.roleId)
                }
            ) return false
            progress.unassigned += holding
        }
        for (roleId in diff.deleted) {
            if (!publish(Res.string.space_role_failed) { service.deleteRole(spaceId, roleId) }) return false
            progress.deleted += roleId
        }
        return true
    }

    /** Runs a space mutation; a refusal ends in its toast and false, an infrastructure failure in [failure] and false. */
    private suspend fun publish(failure: StringResource, call: suspend () -> Outcome<SpaceEventRefusal>): Boolean {
        val outcome = runGuarded { call() }.getOrElse {
            notifyFailure(failure)
            return false
        }
        return when (outcome) {
            Outcome.Published -> true

            is Outcome.Refused -> {
                notify(RefusalText.space(outcome.reason), ToastKind.Error)
                false
            }
        }
    }

    /** Runs a create call and returns the new id; a refusal ends in its toast and null, an infrastructure failure in [failure] and null. */
    private suspend fun <T> create(
        failure: StringResource,
        call: suspend () -> CreateResult<T, SpaceEventRefusal>
    ): T? {
        val result = runGuarded { call() }.getOrElse {
            notifyFailure(failure)
            return null
        }
        return when (result) {
            is CreateResult.Created -> result.value

            is CreateResult.Refused -> {
                notify(RefusalText.space(result.reason), ToastKind.Error)
                null
            }
        }
    }

    /**
     * Puts [roomId] in [slot] of the space's room tree; nothing is written when it already is there. [onSettled] runs
     * when the attempt is over, written or not (not when another call was running and this one was dropped; the pane
     * disables drag and move menus while [busy]).
     */
    fun placeRoom(space: SpaceListItem, roomId: RoomId, slot: RoomSlot, onSettled: () -> Unit) = exclusive {
        try {
            writeRooms(space.details.spaceId, SpaceRoomTree.of(space).place(roomId, slot))
        } finally {
            onSettled()
        }
    }

    /** Moves [roomId] to the end of [category] (null: uncategorised); [onDone] runs once it is written. */
    fun moveRoomToCategory(space: SpaceListItem, roomId: RoomId, category: String?, onDone: () -> Unit) = exclusive {
        if (writeRooms(space.details.spaceId, SpaceRoomTree.of(space).moveToCategory(roomId, category))) onDone()
    }

    /** Renames the category [from] on each of its rooms; a blank [to] removes it. [onDone] runs once it is written. */
    fun renameCategory(space: SpaceListItem, from: String, to: String, onDone: () -> Unit) = exclusive {
        if (writeRooms(space.details.spaceId, SpaceRoomTree.of(space).rename(from, to))) onDone()
    }

    /**
     * Applies [action] to [target] of the space now, outside any draft; a refusal or failure ends in a toast and the
     * member lists simply stay as they are. A resent offer is an admin's `invite` again, which for an account already
     * invited only sends the offer (nothing is written to the space); it confirms with a toast, as nothing else shows it.
     */
    fun manageMember(spaceId: SpaceId, target: AccountId, action: MemberAction) = exclusive {
        val done = publish(Res.string.space_member_failed) {
            val service = runtime.spaces
            when (action) {
                MemberAction.KICK -> service.kick(spaceId, target)
                MemberAction.BAN -> service.ban(spaceId, target)
                MemberAction.UNBAN -> service.unban(spaceId, target)
                MemberAction.GRANT_ADMIN -> service.grantAdmin(spaceId, target)
                MemberAction.REVOKE_ADMIN -> service.revokeAdmin(spaceId, target)
                MemberAction.RESEND_OFFER -> service.invite(spaceId, target)
                MemberAction.WITHDRAW_INVITE -> service.withdrawInvite(spaceId, target)
            }
        }
        if (done && action == MemberAction.RESEND_OFFER) {
            notify(getString(Res.string.space_member_resent), ToastKind.Success)
        }
    }

    /** Archives (owner) or unarchives the space itself now, outside the manage dialog's draft. */
    fun setSpaceArchived(spaceId: SpaceId, archived: Boolean) = exclusive {
        publish(Res.string.space_update_failed) {
            if (archived) runtime.spaces.archiveSpace(spaceId) else runtime.spaces.unarchiveSpace(spaceId)
        }
    }

    /**
     * Leaves the space; the owner passes the `ACTIVE` member who takes over as [successor], anyone else null. [onLeft]
     * runs once the leave is written; the space is gone from [spaces] by then, and an owner's leave shows in
     * [handingOver] until the handover is acknowledged.
     */
    fun leaveSpace(spaceId: SpaceId, successor: AccountId?, onLeft: () -> Unit) = exclusive {
        if (publish(Res.string.space_leave_failed) { runtime.spaces.leave(spaceId, successor) }) onLeft()
    }

    fun setRoomArchived(spaceId: SpaceId, roomId: RoomId, archived: Boolean) = exclusive {
        publish(Res.string.space_room_update_failed) { runtime.spaces.setRoomArchived(spaceId, roomId, archived) }
    }

    /** Writes the metadata of each room in turn; the first refusal or failure stops with its toast and false. */
    private suspend fun writeRooms(spaceId: SpaceId, writes: RoomMetadataWrites): Boolean {
        for ((roomId, fields) in writes) {
            if (!publish(Res.string.space_room_update_failed) {
                    runtime.spaces.setRoomMetadata(spaceId, roomId, fields)
                }
            ) return false
        }
        return true
    }

    fun moveSpace(key: String, slot: RailSlot) = updateRail { it.moveSpace(key, slot) }

    fun moveSpaceUp(key: String) = updateRail { it.moveSpaceUp(key) }

    fun moveSpaceDown(key: String) = updateRail { it.moveSpaceDown(key) }

    fun moveFolder(id: String, index: Int) = updateRail { it.moveFolder(id, index) }

    fun moveFolderUp(id: String) = updateRail { it.moveFolderUp(id) }

    fun moveFolderDown(id: String) = updateRail { it.moveFolderDown(id) }

    /** Drops the space [dragged] onto [target]: into its folder, or both into a new one. */
    fun stack(dragged: String, target: String) = updateRail { it.stack(dragged, target, Uuid.random().toString()) }

    fun toggleFolder(id: String) = updateRail { it.toggleFolder(id) }

    /** Gives the folder [id] the [name] and [colour] (`#RRGGBB`) the user chose; null for either clears it. */
    fun styleFolder(id: String, name: String?, colour: String?) = updateRail { it.styleFolder(id, name, colour) }

    private fun updateRail(operation: (SpaceRail) -> SpaceRail) =
        prefs.update { it.copy(spaceRail = operation(it.spaceRail.reconcile(railKeys(spaces.value)))) }

    private fun railKeys(items: List<SpaceListItem>): List<String> = items.map { roomKey(it.details.spaceId.roomId) }

    fun toggleMuted(roomId: RoomId) = prefs.update { it.copy(mutedRooms = toggled(it.mutedRooms, roomKey(roomId))) }

    fun toggleHidden(roomId: RoomId) = prefs.update { it.copy(hiddenRooms = toggled(it.hiddenRooms, roomKey(roomId))) }

    private fun toggled(keys: List<String>, key: String): List<String> = if (key in keys) keys - key else keys + key

    private fun exclusive(block: suspend () -> Unit) {
        if (!_busy.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                block()
            } finally {
                _busy.value = false
            }
        }
    }

    private suspend fun notifyFailure(message: StringResource) = notify(getString(message), ToastKind.Error)
}

/** The writes of one save that went through so far, with role ids as the draft has them. */
private class SaveProgress {
    var space: Map<String, String?> = emptyMap()
    var joinPolicy: JoinPolicy? = null
    var media: Map<String, ProfileImageChange> = emptyMap()
    val created = mutableListOf<RoleCreation>()
    val createdIds = mutableMapOf<RoleId, RoleId>()
    val updated = mutableListOf<RoleUpdate>()
    val access = mutableListOf<AccessChange>()
    val assigned = mutableListOf<RoleHolding>()
    val unassigned = mutableListOf<RoleHolding>()
    val deleted = mutableListOf<RoleId>()

    /** The id the space knows [roleId] by: the created id of a new role, else [roleId] itself. */
    fun real(roleId: RoleId): RoleId = createdIds[roleId] ?: roleId

    fun written(): SpaceDiff =
        SpaceDiff(space, joinPolicy, media, created, updated, access, assigned, unassigned, deleted)
}
