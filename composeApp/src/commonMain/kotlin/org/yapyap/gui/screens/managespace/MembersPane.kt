package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.EllipsisH
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserShield
import compose.icons.fontawesomeicons.solid.UserTimes
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.screens.shell.RoleChip
import org.yapyap.gui.screens.shell.SpaceRoleChips
import org.yapyap.gui.state.MemberAction
import org.yapyap.gui.state.MemberPermissions
import org.yapyap.gui.state.SpaceMemberRules
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.space_member_actions
import yapyap.composeapp.generated.resources.space_member_ban
import yapyap.composeapp.generated.resources.space_member_grant_admin
import yapyap.composeapp.generated.resources.space_member_kick
import yapyap.composeapp.generated.resources.space_member_resend
import yapyap.composeapp.generated.resources.space_member_revoke_admin
import yapyap.composeapp.generated.resources.space_member_unban
import yapyap.composeapp.generated.resources.space_member_withdraw
import yapyap.composeapp.generated.resources.space_member_you
import yapyap.composeapp.generated.resources.space_members_banned
import yapyap.composeapp.generated.resources.space_members_invited
import yapyap.composeapp.generated.resources.space_role_members

/**
 * The space's accounts as the core knows them now (not the dialog's draft): the `ACTIVE` members with their admin
 * badge and role chips, each with a menu of what the local account ([SpaceMemberRules]) may do to it, then the Invited
 * with Resend offer and Withdraw and the Banned with Unban (admins only). Every action goes to [onAction] and acts at
 * once; [enabled] is false while a write runs.
 */
@Composable
internal fun MembersPane(
    details: SpaceDetails,
    localId: AccountId?,
    accountNames: Map<AccountId, String>,
    enabled: Boolean,
    onAction: (AccountId, MemberAction) -> Unit,
) {
    val unknown = stringResource(Res.string.room_unknown_user)

    fun nameOf(id: AccountId) = accountNames[id] ?: unknown
    fun byStatus(status: RoomMemberStatus) =
        details.members.filter { it.status == status }.sortedBy { nameOf(it.accountId).lowercase() }

    val active = byStatus(RoomMemberStatus.ACTIVE)
    val invited = byStatus(RoomMemberStatus.INVITED)
    val banned = byStatus(RoomMemberStatus.BANNED)
    val customRoles = remember(details) { SpaceRoles.custom(details) }
    val moderator = SpaceMemberRules.canModerate(details.localRole)

    PaneTitle(stringResource(Res.string.space_role_members, active.size))
    active.forEach { member ->
        MemberRow(
            member = member,
            name = nameOf(member.accountId),
            isLocal = member.accountId == localId,
            permissions = SpaceMemberRules.permissions(localId, details.localRole, member),
            roleChips = {
                val held = SpaceRoles.held(member.roles, customRoles)
                if (held.isNotEmpty()) SpaceRoleChips(held, Modifier.padding(top = 4.dp))
            },
            enabled = enabled,
            onAction = { onAction(member.accountId, it) },
        )
    }
    if (invited.isNotEmpty()) {
        PaneTitle(stringResource(Res.string.space_members_invited, invited.size), Modifier.padding(top = 16.dp))
        invited.forEach { member ->
            SimpleRow(nameOf(member.accountId), member.accountId) {
                if (moderator) {
                    YapButton(
                        stringResource(Res.string.space_member_resend),
                        { onAction(member.accountId, MemberAction.RESEND_OFFER) },
                        variant = YapButtonVariant.Secondary,
                        enabled = enabled,
                        compact = true,
                    )
                    Spacer(Modifier.width(8.dp))
                    YapButton(
                        stringResource(Res.string.space_member_withdraw),
                        { onAction(member.accountId, MemberAction.WITHDRAW_INVITE) },
                        variant = YapButtonVariant.Secondary,
                        enabled = enabled,
                        compact = true,
                    )
                }
            }
        }
    }
    if (banned.isNotEmpty()) {
        PaneTitle(stringResource(Res.string.space_members_banned, banned.size), Modifier.padding(top = 16.dp))
        banned.forEach { member ->
            SimpleRow(nameOf(member.accountId), member.accountId) {
                if (moderator) {
                    YapButton(
                        stringResource(Res.string.space_member_unban),
                        { onAction(member.accountId, MemberAction.UNBAN) },
                        variant = YapButtonVariant.Secondary,
                        enabled = enabled,
                        compact = true,
                    )
                }
            }
        }
    }
}

@Composable
private fun SimpleRow(name: String, accountId: AccountId, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        YapAvatar(accountId, name, size = 28.dp)
        BasicText(
            name,
            style = yapType.bodyMd.copy(color = yapColors.textDefault),
            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}

@Composable
private fun MemberRow(
    member: SpaceMemberView,
    name: String,
    isLocal: Boolean,
    permissions: MemberPermissions,
    roleChips: @Composable () -> Unit,
    enabled: Boolean,
    onAction: (MemberAction) -> Unit,
) {
    val colors = yapColors
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        YapAvatar(member.accountId, name, size = 28.dp)
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    name,
                    style = yapType.bodyMd.copy(color = colors.textDefault),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isLocal) {
                    BasicText(
                        stringResource(Res.string.space_member_you),
                        style = yapType.bodyXs.copy(color = colors.textMuted),
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
                Box(Modifier.padding(start = 6.dp)) { RoleChip(member.role) }
            }
            roleChips()
        }
        if (permissions.any) MemberMenu(permissions, enabled, onAction)
    }
}

@Composable
private fun MemberMenu(permissions: MemberPermissions, enabled: Boolean, onAction: (MemberAction) -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        YapIconButton(
            FontAwesomeIcons.Solid.EllipsisH,
            stringResource(Res.string.space_member_actions),
            { menuOpen = true },
            size = 14.dp,
            padding = 6.dp,
            enabled = enabled,
        )
        if (menuOpen) {
            YapContextMenu(
                offset = IntOffset(0, 0),
                items = listOfNotNull(
                    if (permissions.grantAdmin) ContextMenuItem(
                        FontAwesomeIcons.Solid.UserShield,
                        stringResource(Res.string.space_member_grant_admin),
                        onClick = { onAction(MemberAction.GRANT_ADMIN) },
                    ) else null,
                    if (permissions.revokeAdmin) ContextMenuItem(
                        FontAwesomeIcons.Solid.UserMinus,
                        stringResource(Res.string.space_member_revoke_admin),
                        onClick = { onAction(MemberAction.REVOKE_ADMIN) },
                    ) else null,
                    if (permissions.kick) ContextMenuItem(
                        FontAwesomeIcons.Solid.UserTimes,
                        stringResource(Res.string.space_member_kick),
                        danger = true,
                        onClick = { onAction(MemberAction.KICK) },
                    ) else null,
                    if (permissions.ban) ContextMenuItem(
                        FontAwesomeIcons.Solid.Ban,
                        stringResource(Res.string.space_member_ban),
                        danger = true,
                        onClick = { onAction(MemberAction.BAN) },
                    ) else null,
                ),
                onDismiss = { menuOpen = false },
            )
        }
    }
}
