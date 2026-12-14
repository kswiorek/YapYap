package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Crown
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.UserShield
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.room_members_title
import yapyap.composeapp.generated.resources.space_members_members
import yapyap.composeapp.generated.resources.space_member_admin_badge
import yapyap.composeapp.generated.resources.space_member_owner_badge
import yapyap.composeapp.generated.resources.space_members_role_group

/** The `ACTIVE` members listed under [role], a hoisted custom role; null for the final group of everyone else. */
class SpaceMemberGroup(val role: SpaceRoleView?, val members: List<SpaceMemberView>)

/**
 * The non-empty groups of the `ACTIVE` [members]: one per hoisted role of [roles] (the custom roles, highest first),
 * each member under the highest hoisted role they hold, then everyone else. Each group is sorted by name.
 */
fun spaceMemberGroups(
    members: List<SpaceMemberView>,
    names: Map<AccountId, String>,
    roles: List<SpaceRoleView>,
): List<SpaceMemberGroup> {
    val active = members.filter { it.status == RoomMemberStatus.ACTIVE }
    val hoisted = roles.filter { SpaceRoles.hoisted(it) }
    val placed = active.groupBy { member -> hoisted.firstOrNull { it.roleId in member.roles } }
    return (hoisted + null).mapNotNull { role ->
        val group = placed[role]?.sortedBy { names[it.accountId].orEmpty().lowercase() }
        group?.let { SpaceMemberGroup(role, it) }
    }
}

/**
 * The members of the open space, beside any of its rooms: grouped by hoisted role, each row opening the member's
 * profile. Names take the colour of the member's highest coloured role; the owner and the admins carry a badge.
 * Membership follows the space, so there is nothing to add or manage here.
 */
@Composable
fun SpaceMembersPanel(
    members: List<SpaceMemberView>,
    /** The space's custom roles, highest first. */
    roles: List<SpaceRoleView>,
    accounts: Map<AccountId, AccountView>,
    localId: AccountId?,
    onOpenProfile: (AccountId) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val names = remember(accounts) { accounts.mapValues { it.value.displayName } }
    val groups = remember(members, names, roles) { spaceMemberGroups(members, names, roles) }
    Column(modifier.background(colors.bgApp).fillMaxHeight().width(264.dp).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            BasicText(
                stringResource(Res.string.room_members_title, groups.sumOf { it.members.size }),
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.desc_close_panel),
                onClose,
                size = 16.dp,
                padding = 4.dp,
            )
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxSize()) {
            groups.forEach { group ->
                item(key = "h-${group.role?.roleId?.value}") { SectionHeader(groupTitle(group)) }
                items(group.members, key = { "m:${it.accountId.id}" }) { member ->
                    MemberRow(
                        view = accounts[member.accountId],
                        id = member.accountId,
                        role = null,
                        isLocal = member.accountId == localId,
                        onClick = { onOpenProfile(member.accountId) },
                        nameColour = SpaceRoles.nameColour(member.roles, roles),
                        nameBadge = { SpaceRoleBadge(member.role) },
                    )
                }
            }
        }
    }
}

@Composable
private fun groupTitle(group: SpaceMemberGroup): String {
    val role = group.role ?: return stringResource(Res.string.space_members_members, group.members.size)
    return stringResource(
        Res.string.space_members_role_group,
        roleDisplayName(role, isDefault = false),
        group.members.size
    )
}

/** A crown for the owner, a shield for an admin; nothing for a member. */
@Composable
private fun SpaceRoleBadge(role: RoomMemberRole) {
    val (icon, label) = when (role) {
        RoomMemberRole.OWNER -> FontAwesomeIcons.Solid.Crown to stringResource(Res.string.space_member_owner_badge)
        RoomMemberRole.ADMIN -> FontAwesomeIcons.Solid.UserShield to stringResource(Res.string.space_member_admin_badge)
        RoomMemberRole.MEMBER -> return
    }
    YapTooltip(label, Modifier.padding(start = 6.dp)) {
        Icon(icon, label, Modifier.size(11.dp), tint = yapColors.textMuted)
    }
}
