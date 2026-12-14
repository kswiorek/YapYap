package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.screens.createroom.CreateRoomDialog
import org.yapyap.gui.screens.quickswitcher.QuickSwitcher
import org.yapyap.gui.screens.settings.SettingsModal
import org.yapyap.gui.screens.setup.SponsorDialog
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomMembersController
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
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
    data object QuickSwitcher : ShellDialog

    /** Which room the content another app shared goes to ([YapSession.incomingShare]). */
    data object ShareTo : ShellDialog
    data object Sponsor : ShellDialog
    data object EditProfile : ShellDialog
    data object ConfirmCancelOnboarding : ShellDialog
    data class AddMembers(val roomId: RoomId) : ShellDialog
    data class ManageMember(val roomId: RoomId, val accountId: AccountId) : ShellDialog
    data class RemoveMember(val roomId: RoomId, val accountId: AccountId) : ShellDialog
    data class LeaveRoom(val roomId: RoomId) : ShellDialog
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
    items: List<RoomListItem>,
    accounts: List<AccountView>,
    local: AccountView?,
    onOpenRoom: (RoomId) -> Unit,
    onRoomLeft: (RoomId) -> Unit,
    /** Shows a message of a room, as the files page's origin link asks; the dialog is closed first. */
    onOpenMessage: (RoomId, MessageId) -> Unit,
    /** Opens the room the waiting share goes to, which takes it; the dialog is closed first. */
    onShareTo: (RoomId) -> Unit,
    onCancelOnboardingConfirmed: () -> Unit,
) {
    val close = { onDialog(null) }
    when (dialog) {
        null -> Unit
        ShellDialog.Settings -> SettingsModal(
            session, runtime, onClose = close,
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
                creating = creating,
                onDismiss = close,
                onCreate = { name, picked ->
                    members.createRoom(name, picked) { roomId ->
                        close()
                        onOpenRoom(roomId)
                    }
                },
            )
        }

        ShellDialog.QuickSwitcher -> QuickSwitcher(
            items = items,
            onOpen = {
                close()
                onOpenRoom(it)
            },
            onClose = close,
        )

        ShellDialog.ShareTo -> QuickSwitcher(
            items = items,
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
            ProfileEditorModal(local, onDismiss = close)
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
                    onDismiss = close,
                    onConfirm = { picked ->
                        close()
                        members.addMembers(dialog.roomId, picked)
                    },
                )
            }
        }

        is ShellDialog.ManageMember -> {
            val details = items.firstOrNull { it.details.roomId == dialog.roomId }?.details
            val member = details?.members?.firstOrNull { it.accountId == dialog.accountId }
            if (member == null || member.accountId == local?.accountId) {
                LaunchedEffect(dialog) { close() }
            } else {
                val isOwnerTarget = member.role == RoomMemberRole.OWNER
                val isActive = member.status == RoomMemberStatus.ACTIVE
                MemberActionDialog(
                    displayName = accounts.firstOrNull { it.accountId == dialog.accountId }?.displayName
                        ?: stringResource(Res.string.room_unknown_user),
                    isOwnerTarget = isOwnerTarget,
                    isActiveTarget = isActive,
                    showGrant = isActive && member.role == RoomMemberRole.MEMBER,
                    showRevoke = isActive && member.role == RoomMemberRole.ADMIN,
                    showRemove = isActive && !isOwnerTarget,
                    onGrant = {
                        close()
                        members.grantAdmin(dialog.roomId, dialog.accountId)
                    },
                    onRevoke = {
                        close()
                        members.revokeAdmin(dialog.roomId, dialog.accountId)
                    },
                    onRemove = { onDialog(ShellDialog.RemoveMember(dialog.roomId, dialog.accountId)) },
                    onDismiss = close,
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
            val details = remember(dialog, items) { items.firstOrNull { it.details.roomId == dialog.roomId }?.details }
            val localId = local?.accountId
            val isOwner = details?.members?.firstOrNull { it.accountId == localId }?.role == RoomMemberRole.OWNER
            val successors = remember(details, accounts, localId) {
                val activeIds = details?.members
                    ?.filter { it.status == RoomMemberStatus.ACTIVE && it.accountId != localId }
                    ?.map { it.accountId }?.toSet().orEmpty()
                accounts.filter { it.accountId in activeIds }.sortedBy { it.displayName.lowercase() }
            }
            LeaveRoomDialog(
                isOwner = isOwner,
                successors = successors,
                onConfirm = { successor ->
                    close()
                    members.leaveRoom(dialog.roomId, successor) { onRoomLeft(dialog.roomId) }
                },
                onDismiss = close,
            )
        }
    }
}
