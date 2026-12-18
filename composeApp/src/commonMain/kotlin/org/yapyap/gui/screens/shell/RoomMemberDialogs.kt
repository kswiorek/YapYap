package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.DotCircle
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.TrashAlt
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserPlus
import compose.icons.fontawesomeicons.solid.UserShield
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountMultiPicker
import org.yapyap.gui.components.AccountPickList
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogFrame
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_role
import yapyap.composeapp.generated.resources.desc_selected
import yapyap.composeapp.generated.resources.leave_body
import yapyap.composeapp.generated.resources.leave_confirm
import yapyap.composeapp.generated.resources.leave_no_successor
import yapyap.composeapp.generated.resources.leave_successor_body
import yapyap.composeapp.generated.resources.leave_successor_title
import yapyap.composeapp.generated.resources.leave_title
import yapyap.composeapp.generated.resources.leave_transfer_confirm
import yapyap.composeapp.generated.resources.member_role_owner
import yapyap.composeapp.generated.resources.room_add_confirm
import yapyap.composeapp.generated.resources.room_add_empty
import yapyap.composeapp.generated.resources.room_add_search
import yapyap.composeapp.generated.resources.room_add_title
import yapyap.composeapp.generated.resources.room_make_admin
import yapyap.composeapp.generated.resources.room_manage_title
import yapyap.composeapp.generated.resources.room_no_actions
import yapyap.composeapp.generated.resources.room_owner_note
import yapyap.composeapp.generated.resources.room_remove_member
import yapyap.composeapp.generated.resources.room_revoke_admin
import yapyap.composeapp.generated.resources.room_role_admin
import yapyap.composeapp.generated.resources.room_role_member

/**
 * Multi-select add-member picker with a per-member role dropdown.
 * The backend has no add-with-role call: the caller adds first, then grants
 * admin where requested, and reports both outcomes honestly.
 */
@Composable
fun AddMembersDialog(
    candidates: List<AccountView>,
    defaults: Set<AccountId>,
    onDismiss: () -> Unit,
    onConfirm: (Map<AccountId, RoomMemberRole>) -> Unit,
) {
    val colors = yapColors
    // Presence = selected; value = room role assigned on add (default MEMBER).
    var selected by remember { mutableStateOf(mapOf<AccountId, RoomMemberRole>()) }
    var expandedFor by remember { mutableStateOf<AccountId?>(null) }

    fun toggle(id: AccountId) {
        val cur = selected.toMutableMap()
        if (cur.remove(id) == null) cur[id] = RoomMemberRole.MEMBER
        else if (expandedFor == id) expandedFor = null
        selected = cur
    }

    @Composable
    fun roleLabel(role: RoomMemberRole): String = when (role) {
        RoomMemberRole.MEMBER -> stringResource(Res.string.room_role_member)
        RoomMemberRole.ADMIN -> stringResource(Res.string.room_role_admin)
        RoomMemberRole.OWNER -> stringResource(Res.string.member_role_owner)
    }
    YapFormDialog(
        title = stringResource(Res.string.room_add_title),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel = stringResource(Res.string.room_add_confirm),
        confirmIcon = FontAwesomeIcons.Solid.UserPlus,
        confirmEnabled = selected.isNotEmpty(),
        onConfirm = { onConfirm(selected) },
        onDismiss = onDismiss,
    ) {
        AccountMultiPicker(
            candidates = candidates,
            defaults = defaults,
            selected = selected.keys,
            onToggle = ::toggle,
            searchPlaceholder = stringResource(Res.string.room_add_search),
            emptyText = { stringResource(Res.string.room_add_empty) },
            trailing = { account ->
                val role = selected[account.accountId]
                if (role != null) {
                    val expanded = expandedFor == account.accountId
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(YapRadius.sm))
                            .background(colors.modSubtle)
                            .clickable { expandedFor = if (expanded) null else account.accountId }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BasicText(
                                roleLabel(role),
                                style = yapType.bodyXsMedium.copy(color = colors.textDefault),
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                if (expanded) FontAwesomeIcons.Solid.ChevronUp
                                else FontAwesomeIcons.Solid.ChevronDown,
                                stringResource(Res.string.desc_role),
                                Modifier.size(12.dp),
                                colors.textMuted,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                }
            },
            detail = { account ->
                val role = selected[account.accountId]
                if (role != null && expandedFor == account.accountId) {
                    // Only MEMBER/ADMIN are grantable; OWNER transfers
                    // solely via leave-with-successor.
                    listOf(RoomMemberRole.MEMBER, RoomMemberRole.ADMIN).forEach { option ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    selected = selected + (account.accountId to option)
                                    expandedFor = null
                                }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                roleLabel(option),
                                style = yapType.bodySm.copy(
                                    color = if (option == role) colors.textStrong else colors.textSubtle,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            if (option == role) {
                                Icon(
                                    FontAwesomeIcons.Solid.DotCircle,
                                    stringResource(Res.string.desc_selected),
                                    Modifier.size(16.dp),
                                    colors.brand,
                                )
                            }
                        }
                    }
                }
            },
        )
    }
}

/**
 * Per-member admin actions for a non-self member. Owner targets and
 * non-ACTIVE targets render a note only — never actions.
 */
@Composable
fun MemberActionDialog(
    displayName: String,
    isOwnerTarget: Boolean,
    isActiveTarget: Boolean,
    showGrant: Boolean,
    showRevoke: Boolean,
    showRemove: Boolean,
    onGrant: () -> Unit,
    onRevoke: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = yapColors
    YapDialogFrame(title = stringResource(Res.string.room_manage_title, displayName), onDismiss = onDismiss) {
        if (isOwnerTarget) {
            BasicText(stringResource(Res.string.room_owner_note), style = yapType.bodySm.copy(color = colors.textMuted))
        } else if (!isActiveTarget) {
            BasicText(stringResource(Res.string.room_no_actions), style = yapType.bodySm.copy(color = colors.textMuted))
        } else {
            if (showGrant) {
                MemberActionRow(
                    FontAwesomeIcons.Solid.UserShield,
                    stringResource(Res.string.room_make_admin),
                    colors.textDefault,
                    onGrant,
                )
            }
            if (showRevoke) {
                MemberActionRow(
                    FontAwesomeIcons.Solid.UserMinus,
                    stringResource(Res.string.room_revoke_admin),
                    colors.textDefault,
                    onRevoke,
                )
            }
            if (showRemove) {
                MemberActionRow(
                    FontAwesomeIcons.Solid.TrashAlt,
                    stringResource(Res.string.room_remove_member),
                    colors.danger,
                    onRemove,
                )
            }
        }
    }
}

@Composable
private fun MemberActionRow(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .clickable(onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint)
        Spacer(Modifier.width(10.dp))
        BasicText(label, style = yapType.bodySmMedium.copy(color = tint), modifier = Modifier.weight(1f))
    }
}

/**
 * Owner-aware leave: non-owners get a plain confirm; owners must pick an
 * ACTIVE successor (backend refuses owner leave without one). No eligible
 * successor means no confirm — the dialog says so honestly.
 */
@Composable
fun LeaveRoomDialog(
    isOwner: Boolean,
    successors: List<AccountView>,
    onConfirm: (AccountId?) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = yapColors
    var picked by remember(successors) { mutableStateOf<AccountId?>(null) }
    YapFormDialog(
        title = stringResource(if (isOwner) Res.string.leave_successor_title else Res.string.leave_title),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel = stringResource(if (isOwner) Res.string.leave_transfer_confirm else Res.string.leave_confirm),
        confirmIcon = FontAwesomeIcons.Solid.SignOutAlt,
        confirmEnabled = !isOwner || picked != null,
        onConfirm = { onConfirm(if (isOwner) picked else null) },
        onDismiss = onDismiss,
        confirmVariant = YapButtonVariant.Danger,
    ) {
        BasicText(
            stringResource(if (isOwner) Res.string.leave_successor_body else Res.string.leave_body),
            style = yapType.bodySm.copy(color = colors.textSubtle),
        )
        if (isOwner) {
            if (successors.isEmpty()) {
                BasicText(
                    stringResource(Res.string.leave_no_successor),
                    style = yapType.bodySm.copy(color = colors.danger),
                    modifier = Modifier.padding(top = 12.dp),
                )
            } else {
                AccountPickList(
                    accounts = successors,
                    selected = setOfNotNull(picked),
                    onPick = { picked = it },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
    }
}
