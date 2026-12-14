package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.CreateRoleResult
import org.yapyap.orchestrator.runtime.space.CreateSpaceResult
import org.yapyap.orchestrator.runtime.space.CreateSpaceRoomResult
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceEventOutcome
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
import yapyap.composeapp.generated.resources.room_empty_title
import yapyap.composeapp.generated.resources.space_create_failed
import yapyap.composeapp.generated.resources.space_invite_failed
import yapyap.composeapp.generated.resources.space_invite_sent
import yapyap.composeapp.generated.resources.space_offer_accept_failed
import yapyap.composeapp.generated.resources.space_offer_accepted
import yapyap.composeapp.generated.resources.space_offer_dismiss_failed
import yapyap.composeapp.generated.resources.space_role_failed
import yapyap.composeapp.generated.resources.space_room_create_failed
import yapyap.composeapp.generated.resources.space_update_failed
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** A linked room of a space the local account is in, ready for the sidebar and the chat. */
data class SpaceRoomItem(
    val spaceId: SpaceId,
    val item: RoomListItem,
    val access: RoomAccess,
    /** Kept out of the sidebar by the local account; the room is never left (R9). */
    val hidden: Boolean,
)

data class SpaceListItem(
    val details: SpaceDetails,
    val rooms: List<SpaceRoomItem>,
) {
    /** Whether the local account may create rooms here. */
    val canCreateRooms: Boolean
        get() = details.localRole == RoomMemberRole.OWNER || details.localRole == RoomMemberRole.ADMIN

    /** Admins invite; any member of an open space shares an offer. Nobody invites into an archived space. */
    val canInvite: Boolean
        get() = !details.archived && (canCreateRooms || details.joinPolicy == JoinPolicy.OPEN)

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
 * The spaces of the sidebar: each with the linked rooms the local account is in, the pending offers, and the
 * create flows. Space rooms are muted or hidden locally, never left. Every outcome that fails ends in a toast
 * through [notify]; refusals show their [RefusalText], infrastructure failures a fixed message.
 */
class SpacesController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
    private val prefs: UiPreferencesController,
    private val notify: (String, ToastKind) -> Unit,
) {
    private val previewTick = MutableStateFlow(0L)
    private val _spaces = MutableStateFlow<List<SpaceListItem>>(emptyList())
    val spaces: StateFlow<List<SpaceListItem>> = _spaces.asStateFlow()

    /** The rail's order and folders: the saved arrangement reconciled with the spaces that exist now, in core order. */
    val rail: StateFlow<SpaceRail> = combine(spaces, prefs.prefs) { items, p ->
        p.spaceRail.reconcile(railKeys(items))
    }.stateIn(scope, SharingStarted.Eagerly, SpaceRail())

    /** Invitations not yet answered, oldest first; the core drops them after their lifetime. */
    val offers: StateFlow<List<SpaceOfferView>> get() = runtime.spaces.offers

    private val _busy = MutableStateFlow(false)

    /**
     * True while one of the space calls (create, offer, invite, save) runs; a second one is dropped, so the buttons that
     * start them are disabled meanwhile.
     */
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    fun start() {
        scope.launch {
            // Room details and previews have no flow of their own: the rooms stream and incoming messages re-read them.
            combine(
                runtime.spaces.spaces,
                runtime.rooms.rooms,
                runtime.identity.localAccount,
                prefs.prefs,
                previewTick,
            ) { spaces, _, local, p, _ -> SpaceInputs(spaces, local?.accountId, p) }
                // A burst of changes restarts the rebuild instead of queueing one full rebuild per change.
                .collectLatest { input ->
                    _spaces.value = buildItems(
                        input.spaces,
                        input.localId,
                        input.prefs.lastReadAt,
                        input.prefs.pinnedRooms,
                        input.prefs.mutedRooms,
                        input.prefs.hiddenRooms,
                    )
                }
        }
        scope.launch {
            runtime.messaging.incomingMessageEvents.collect {
                previewTick.value = Clock.System.now().toEpochMilliseconds()
            }
        }
    }

    private class SpaceInputs(val spaces: List<SpaceDetails>, val localId: AccountId?, val prefs: UiPreferences)

    private suspend fun buildItems(
        spaces: List<SpaceDetails>,
        localId: AccountId?,
        lastReadAt: Map<String, Long>,
        pinned: List<String>,
        muted: List<String>,
        hidden: List<String>,
    ): List<SpaceListItem> {
        val emptyTitle = getString(Res.string.room_empty_title)
        return spaces.map { details ->
            val rooms = details.rooms.mapNotNull { view ->
                val room = runGuarded { runtime.rooms.room(view.roomId) }.getOrNull() ?: return@mapNotNull null
                val item = roomListItem(
                    details = room,
                    preview = readPreview(runtime.messaging, room),
                    title = view.name.ifBlank { emptyTitle },
                    localId = localId,
                    lastReadAt = lastReadAt,
                    pinned = pinned,
                    muted = muted,
                )
                SpaceRoomItem(
                    spaceId = details.spaceId,
                    item = item,
                    access = roomAccess(view.accessBits, archived = view.archived || details.archived),
                    hidden = roomKey(view.roomId) in hidden,
                )
            }
            SpaceListItem(details, rooms)
        }
    }

    /** Creates a space named [name]; [onCreated] gets its id. */
    fun createSpace(name: String, onCreated: (SpaceId) -> Unit) = exclusive {
        val result = runGuarded { runtime.spaces.createSpace(name) }.getOrElse {
            notifyFailure(Res.string.space_create_failed)
            return@exclusive
        }
        when (result) {
            is CreateSpaceResult.Created -> {
                onCreated(result.spaceId)
            }

            is CreateSpaceResult.Refused -> notify(RefusalText.space(result.reason), ToastKind.Error)
        }
    }

    /** Creates a room in [spaceId] whose default role holds [defaultRoleBits]; [onCreated] gets its id. */
    fun createRoom(
        spaceId: SpaceId,
        name: String,
        type: RoomType,
        defaultRoleBits: Set<AccessBit>,
        onCreated: (RoomId) -> Unit,
    ) = exclusive {
        val result = runGuarded { runtime.spaces.createRoom(spaceId, name, type, defaultRoleBits) }.getOrElse {
            notifyFailure(Res.string.space_room_create_failed)
            return@exclusive
        }
        when (result) {
            is CreateSpaceRoomResult.Created -> {
                onCreated(result.roomId)
            }

            is CreateSpaceRoomResult.Refused -> notify(RefusalText.space(result.reason), ToastKind.Error)
        }
    }

    /** Accepts the offer; one already being joined is left alone, and the guard drops a second call while one runs. */
    fun acceptOffer(offer: SpaceOfferView) = exclusive {
        if (offer.joining) return@exclusive
        val outcome = runGuarded { runtime.spaces.acceptOffer(offer.spaceId, offer.inviter) }.getOrElse {
            notifyFailure(Res.string.space_offer_accept_failed)
            return@exclusive
        }
        when (outcome) {
            SpaceEventOutcome.Published -> notify(getString(Res.string.space_offer_accepted), ToastKind.Success)

            is SpaceEventOutcome.Refused -> notify(RefusalText.space(outcome.reason), ToastKind.Error)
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
                SpaceEventOutcome.Published -> sent++

                is SpaceEventOutcome.Refused -> notify(RefusalText.space(outcome.reason), ToastKind.Error)
            }
        }
        if (sent > 0) notify(getPluralString(Res.plurals.space_invite_sent, sent, sent), ToastKind.Success)
        onDone()
    }

    /**
     * Writes what [draft] changed from its baseline, in this order: the space's name and description, the new roles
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
        for (creation in diff.created) {
            val result = runGuarded { service.createRole(spaceId, creation.fields) }.getOrElse {
                notifyFailure(Res.string.space_role_failed)
                return false
            }
            when (result) {
                is CreateRoleResult.Created -> {
                    progress.createdIds[creation.roleId] = result.roleId
                    progress.created += creation
                }

                is CreateRoleResult.Refused -> {
                    notify(RefusalText.space(result.reason), ToastKind.Error)
                    return false
                }
            }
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
    private suspend fun publish(failure: StringResource, call: suspend () -> SpaceEventOutcome): Boolean {
        val outcome = runGuarded { call() }.getOrElse {
            notifyFailure(failure)
            return false
        }
        return when (outcome) {
            SpaceEventOutcome.Published -> true

            is SpaceEventOutcome.Refused -> {
                notify(RefusalText.space(outcome.reason), ToastKind.Error)
                false
            }
        }
    }

    fun moveSpace(key: String, slot: RailSlot) = updateRail { it.moveSpace(key, slot) }

    fun moveFolder(id: String, index: Int) = updateRail { it.moveFolder(id, index) }

    /** Drops the space [dragged] onto [target]: into its folder, or both into a new one. */
    fun stack(dragged: String, target: String) = updateRail { it.stack(dragged, target, Uuid.random().toString()) }

    fun toggleFolder(id: String) = updateRail { it.toggleFolder(id) }

    private fun updateRail(operation: (SpaceRail) -> SpaceRail) =
        prefs.update { it.copy(spaceRail = operation(it.spaceRail.reconcile(railKeys(_spaces.value)))) }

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
    val created = mutableListOf<RoleCreation>()
    val createdIds = mutableMapOf<RoleId, RoleId>()
    val updated = mutableListOf<RoleUpdate>()
    val access = mutableListOf<AccessChange>()
    val assigned = mutableListOf<RoleHolding>()
    val unassigned = mutableListOf<RoleHolding>()
    val deleted = mutableListOf<RoleId>()

    /** The id the space knows [roleId] by: the created id of a new role, else [roleId] itself. */
    fun real(roleId: RoleId): RoleId = createdIds[roleId] ?: roleId

    fun written(): SpaceDiff = SpaceDiff(space, created, updated, access, assigned, unassigned, deleted)
}
