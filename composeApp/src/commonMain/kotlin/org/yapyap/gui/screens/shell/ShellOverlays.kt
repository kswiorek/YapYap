package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.screens.createroom.CreateRoomDialog
import org.yapyap.gui.screens.createspace.CreateSpaceDialog
import org.yapyap.gui.screens.createspace.CreateSpaceRoomDialog
import org.yapyap.gui.screens.managespace.ManageSpaceDialog
import org.yapyap.gui.screens.quickswitcher.QuickSwitcher
import org.yapyap.gui.screens.settings.SettingsModal
import org.yapyap.gui.screens.setup.SponsorDialog
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.AccountSettingsController
import org.yapyap.gui.state.CallController
import org.yapyap.gui.state.FriendsController
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomPlacement
import org.yapyap.gui.state.existingConversation
import org.yapyap.gui.state.pickerDefaults
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.state.SpaceRoomTree
import org.yapyap.gui.state.SpacesController
import org.yapyap.gui.state.UpdateController
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.block_body
import yapyap.composeapp.generated.resources.account_block
import yapyap.composeapp.generated.resources.block_title
import yapyap.composeapp.generated.resources.cancel_join_body
import yapyap.composeapp.generated.resources.cancel_join_confirm
import yapyap.composeapp.generated.resources.cancel_join_title
import yapyap.composeapp.generated.resources.room_remove_body
import yapyap.composeapp.generated.resources.room_remove_confirm
import yapyap.composeapp.generated.resources.room_remove_title
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.share_to_title

/** The one modal the shell shows at a time. */
sealed interface ShellDialog {
    data object Settings : ShellDialog
    data object CreateRoom : ShellDialog
    data object CreateSpace : ShellDialog
    data class CreateSpaceRoom(val spaceId: SpaceId) : ShellDialog
    data class ManageSpace(val spaceId: SpaceId) : ShellDialog
    data class SpaceProfile(val spaceId: SpaceId) : ShellDialog
    data class InviteToSpace(val spaceId: SpaceId) : ShellDialog
    data class LeaveSpace(val spaceId: SpaceId) : ShellDialog
    data class MoveToCategory(val spaceId: SpaceId, val roomId: RoomId) : ShellDialog
    data class RenameCategory(val spaceId: SpaceId, val category: String) : ShellDialog
    data object QuickSwitcher : ShellDialog

    /** What to share in the call this device is in; closes when the call ends. */
    data object ShareScreen : ShellDialog

    /** Which room the content another app shared goes to ([YapSession.incomingShare]). */
    data object ShareTo : ShellDialog
    data object Sponsor : ShellDialog
    data object EditProfile : ShellDialog

    /**
     * [spaceId] is the space the profile was opened from; its roles of the account are shown. [roomId] is the group
     * room outside a space it was opened from; the room's admins manage the member there.
     */
    data class UserProfile(val accountId: AccountId, val spaceId: SpaceId?, val roomId: RoomId?) : ShellDialog
    data object ConfirmCancelOnboarding : ShellDialog
    data class AddMembers(val roomId: RoomId) : ShellDialog
    data class RemoveMember(val roomId: RoomId, val accountId: AccountId) : ShellDialog
    data class LeaveRoom(val roomId: RoomId) : ShellDialog

    /** Archiving a group the account is in asks whether to leave it too; any other room is archived at once. */
    data class ArchiveRoom(val roomId: RoomId) : ShellDialog

    /** Blocking [accountId] ends the friendship and moves their rooms to Blocked: asked first. */
    data class ConfirmBlock(val accountId: AccountId) : ShellDialog
}

/**
 * Draws [dialog] over the shell. Room-level overlays render here, at window level, because the
 * panel that opens them sits inside the shell row, where a full-size scrim would black out the chat.
 */
@Composable
fun ShellOverlays(
    dialog: ShellDialog?,
    onDialog: (ShellDialog?) -> Unit,
    session: YapSession,
    runtime: OrchestratorRuntime,
    members: RoomMembersController,
    memberActions: (RoomId) -> RoomMemberActions,
    friends: FriendsController,
    accountSettings: AccountSettingsController,
    updates: UpdateController,
    spacesController: SpacesController,
    calls: CallController,
    items: List<RoomListItem>,
    spaces: List<SpaceListItem>,
    accounts: List<AccountView>,
    local: AccountView?,
    onOpenRoom: (RoomId) -> Unit,
    /** The room was left or archived: its chat closes. */
    onRoomPutAway: (RoomId) -> Unit,
    /** Shows a message of a room, as the files page's origin link asks; the dialog is closed first. */
    onOpenMessage: (RoomId, MessageId) -> Unit,
    /** Opens the room the waiting share goes to, which takes it; the dialog is closed first. */
    onShareTo: (RoomId) -> Unit,
    onCancelOnboardingConfirmed: () -> Unit,
) {
    val close = { onDialog(null) }
    val relations by friends.relations.collectAsState()
    val selfRoom = remember(items) { items.firstOrNull { it.details.type == RoomType.SELF }?.details?.roomId }
    val openNotes = selfRoom?.let {
        {
            close()
            onOpenRoom(it)
        }
    }
    // Every account picker lists the friends and the members of the Main list's rooms until a name is typed.
    val defaults = remember(relations, items, local) { pickerDefaults(relations, items, local?.accountId) }
    when (dialog) {
        null -> Unit
        ShellDialog.Settings -> SettingsModal(
            session, runtime, accountSettings, updates, onClose = close,
            onOpenMessage = { roomId, messageId ->
                close()
                onOpenMessage(roomId, messageId)
            },
        )
        ShellDialog.CreateRoom -> {
            val creating by members.creating.collectAsState()
            CreateRoomDialog(
                accounts = accounts,
                localId = local?.accountId,
                defaults = defaults,
                creating = creating,
                existing = { chosen -> existingConversation(items, local?.accountId, chosen) },
                onShowExisting = {
                    close()
                    onOpenRoom(it)
                },
                onOpenNotes = openNotes,
                onDismiss = close,
                onCreate = { name, picked ->
                    members.createRoom(name, picked) { roomId ->
                        close()
                        onOpenRoom(roomId)
                    }
                },
            )
        }

        ShellDialog.CreateSpace -> {
            val busy by spacesController.busy.collectAsState()
            CreateSpaceDialog(
                creating = busy,
                onDismiss = close,
                onCreate = { name -> spacesController.createSpace(name) { close() } },
            )
        }

        is ShellDialog.CreateSpaceRoom -> {
            val busy by spacesController.busy.collectAsState()
            CreateSpaceRoomDialog(
                creating = busy,
                onDismiss = close,
                onCreate = { name, type, bits ->
                    spacesController.createRoom(dialog.spaceId, name, type, bits) { roomId ->
                        close()
                        onOpenRoom(roomId)
                    }
                },
            )
        }

        is ShellDialog.ManageSpace -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val busy by spacesController.busy.collectAsState()
                val accountNames = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
                ManageSpaceDialog(
                    details = space.details,
                    rooms = space.rooms,
                    accountNames = accountNames,
                    localId = local?.accountId,
                    saving = busy,
                    onDismiss = close,
                    onMemberAction = { target, action ->
                        spacesController.manageMember(dialog.spaceId, target, action)
                    },
                    onSetArchived = { archived -> spacesController.setSpaceArchived(dialog.spaceId, archived) },
                    onSave = { draft, onStopped ->
                        spacesController.saveSpace(
                            draft,
                            onSaved = close,
                            onStopped = onStopped
                        )
                    },
                    onChooseImage = spacesController::chooseImage,
                    onDiscardImages = spacesController::discardImages,
                )
            }
        }

        is ShellDialog.SpaceProfile -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                SpaceProfileModal(
                    space = space,
                    onInvite = { onDialog(ShellDialog.InviteToSpace(dialog.spaceId)) },
                    onManage = { onDialog(ShellDialog.ManageSpace(dialog.spaceId)) },
                    onDismiss = close,
                )
            }
        }

        is ShellDialog.LeaveSpace -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val accountNames = remember(accounts) { accounts.associate { it.accountId to it.displayName } }
                LeaveSpaceDialog(
                    space = space,
                    accountNames = accountNames,
                    onDismiss = close,
                    onLeave = { successor -> spacesController.leaveSpace(dialog.spaceId, successor, onLeft = close) },
                )
            }
        }

        is ShellDialog.MoveToCategory -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val busy by spacesController.busy.collectAsState()
                val tree = remember(space) { SpaceRoomTree.of(space) }
                MoveToCategoryDialog(
                    categories = tree.categoryNames,
                    current = tree.categoryOf(dialog.roomId),
                    busy = busy,
                    onDismiss = close,
                    onMove = { spacesController.moveRoomToCategory(space, dialog.roomId, it, onDone = close) },
                )
            }
        }

        is ShellDialog.RenameCategory -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val busy by spacesController.busy.collectAsState()
                RenameCategoryDialog(
                    current = dialog.category,
                    busy = busy,
                    onDismiss = close,
                    onRename = { spacesController.renameCategory(space, dialog.category, it, onDone = close) },
                )
            }
        }

        is ShellDialog.InviteToSpace -> {
            val space = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }
            if (space == null || !space.canInvite) {
                LaunchedEffect(dialog) { close() }
            } else {
                val busy by spacesController.busy.collectAsState()
                val candidates = remember(space, accounts, local) { space.inviteCandidates(accounts, local?.accountId) }
                val invited = remember(space) {
                    space.details.members.filter { it.status == RoomMemberStatus.INVITED }.map { it.accountId }.toSet()
                }
                SpaceInviteDialog(
                    spaceName = space.details.name,
                    candidates = candidates,
                    defaults = defaults,
                    invited = invited,
                    sending = busy,
                    onDismiss = close,
                    onConfirm = { targets -> spacesController.invite(space, targets) { close() } },
                )
            }
        }

        ShellDialog.QuickSwitcher -> QuickSwitcher(
            items = items.filter { it.placement != RoomPlacement.HIDDEN && it.placement != RoomPlacement.BLOCKED },
            onOpen = {
                close()
                onOpenRoom(it)
            },
            onClose = close,
        )

        ShellDialog.ShareScreen -> {
            val call by calls.current.collectAsState()
            if (call == null) {
                LaunchedEffect(Unit) { close() }
            } else {
                ScreenPickerDialog(
                    load = calls::listScreens,
                    loadAudioApps = if (calls.shareOneApp()) calls::listAudioApps else null,
                    saved = calls.savedStreamQuality(),
                    hardwareEncoding = calls.hardwareEncoding(),
                    onPick = { device, app, quality ->
                        close()
                        calls.shareScreen(device, quality, app)
                    },
                    onDismiss = close,
                )
            }
        }

        // Only a room the account may write in takes what is shared; a read-only device writes nowhere.
        ShellDialog.ShareTo -> QuickSwitcher(
            items = if (LocalReadOnly.current) emptyList() else items.filter { it.access.canWrite },
            onOpen = {
                close()
                onShareTo(it)
            },
            onClose = {
                close()
                session.takeShare()
            },
            title = stringResource(Res.string.share_to_title),
        )

        ShellDialog.EditProfile -> if (local == null) {
            LaunchedEffect(dialog) { close() }
        } else {
            ProfileEditorModal(session, runtime, local, onDismiss = close)
        }

        is ShellDialog.UserProfile -> {
            val account = accounts.firstOrNull { it.accountId == dialog.accountId }
            if (account == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val roles = remember(spaces, dialog) {
                    val details = spaces.firstOrNull { it.details.spaceId == dialog.spaceId }?.details
                    val held = details?.members?.firstOrNull { it.accountId == dialog.accountId }?.roles.orEmpty()
                    details?.let { SpaceRoles.held(held, SpaceRoles.custom(it)) }.orEmpty()
                }
                val room = items.firstOrNull { it.details.roomId == dialog.roomId }?.details
                UserProfileModal(
                    account = account,
                    roles = roles,
                    roomItems = room?.let {
                        roomMemberItems(it, account.accountId, local?.accountId, memberActions(it.roomId))
                    }.orEmpty(),
                    isLocal = account.accountId == local?.accountId,
                    onEdit = { onDialog(ShellDialog.EditProfile) },
                    onOpenNotes = openNotes,
                    onDismiss = close,
                )
            }
        }

        is ShellDialog.ConfirmBlock -> {
            val name = accounts.firstOrNull { it.accountId == dialog.accountId }?.displayName
                ?: stringResource(Res.string.room_unknown_user)
            ConfirmDialog(
                title = stringResource(Res.string.block_title, name),
                body = stringResource(Res.string.block_body),
                confirmLabel = stringResource(Res.string.account_block),
                onConfirm = {
                    close()
                    friends.block(dialog.accountId)
                },
                onCancel = close,
            )
        }

        ShellDialog.Sponsor -> SponsorDialog(runtime = runtime, session = session, onDismiss = close)
        ShellDialog.ConfirmCancelOnboarding -> ConfirmDialog(
            title = stringResource(Res.string.cancel_join_title),
            body = stringResource(Res.string.cancel_join_body),
            confirmLabel = stringResource(Res.string.cancel_join_confirm),
            onConfirm = {
                close()
                onCancelOnboardingConfirmed()
            },
            onCancel = close,
        )

        is ShellDialog.AddMembers -> {
            val details = items.firstOrNull { it.details.roomId == dialog.roomId }?.details
            if (details == null) {
                LaunchedEffect(dialog) { close() }
            } else {
                val activeIds = remember(details) {
                    details.members.filter { it.status == RoomMemberStatus.ACTIVE }.map { it.accountId }.toSet()
                }
                val candidates = remember(accounts, activeIds) {
                    accounts.filter { it.accountId !in activeIds }.sortedBy { it.displayName.lowercase() }
                }
                AddMembersDialog(
                    candidates = candidates,
                    defaults = defaults,
                    onDismiss = close,
                    onConfirm = { picked ->
                        close()
                        members.addMembers(dialog.roomId, picked)
                    },
                )
            }
        }

        is ShellDialog.RemoveMember -> {
            val name = accounts.firstOrNull { it.accountId == dialog.accountId }?.displayName
                ?: stringResource(Res.string.room_unknown_user)
            ConfirmDialog(
                title = stringResource(Res.string.room_remove_title, name),
                body = stringResource(Res.string.room_remove_body, name),
                confirmLabel = stringResource(Res.string.room_remove_confirm),
                onConfirm = {
                    close()
                    members.removeMember(dialog.roomId, dialog.accountId)
                },
                onCancel = close,
            )
        }

        is ShellDialog.LeaveRoom -> {
            val terms = leavingTerms(items, dialog.roomId, accounts, local)
            LeaveRoomDialog(
                isOwner = terms.isOwner,
                successors = terms.successors,
                onConfirm = { successor, archive ->
                    close()
                    members.leaveRoom(dialog.roomId, successor) {
                        if (archive) accountSettings.setHidden(dialog.roomId, true)
                        onRoomPutAway(dialog.roomId)
                    }
                },
                onDismiss = close,
            )
        }

        is ShellDialog.ArchiveRoom -> {
            val terms = leavingTerms(items, dialog.roomId, accounts, local)
            val archive = {
                accountSettings.setHidden(dialog.roomId, true)
                onRoomPutAway(dialog.roomId)
            }
            ArchiveRoomDialog(
                isOwner = terms.isOwner,
                successors = terms.successors,
                onConfirm = { leave, successor ->
                    close()
                    // A room it could not leave is not archived either.
                    if (leave) members.leaveRoom(dialog.roomId, successor, onLeft = archive) else archive()
                },
                onDismiss = close,
            )
        }
    }
}

/** What leaving a room takes: its owner hands it to one of the [successors]. */
private class LeavingTerms(val isOwner: Boolean, val successors: List<AccountView>)

@Composable
private fun leavingTerms(
    items: List<RoomListItem>,
    roomId: RoomId,
    accounts: List<AccountView>,
    local: AccountView?,
): LeavingTerms = remember(items, roomId, accounts, local) {
    val members = items.firstOrNull { it.details.roomId == roomId }?.details?.members.orEmpty()
    val localId = local?.accountId
    val others = members.filter { it.status == RoomMemberStatus.ACTIVE && it.accountId != localId }
        .map { it.accountId }.toSet()
    LeavingTerms(
        isOwner = members.firstOrNull { it.accountId == localId }?.role == RoomMemberRole.OWNER,
        successors = accounts.filter { it.accountId in others }.sortedBy { it.displayName.lowercase() },
    )
}
