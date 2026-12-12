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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.room_members_title
import yapyap.composeapp.generated.resources.space_members_admins
import yapyap.composeapp.generated.resources.space_members_members
import yapyap.composeapp.generated.resources.space_members_owner

/** The `ACTIVE` members holding [role], by display name. */
class SpaceMemberGroup(val role: RoomMemberRole, val members: List<SpaceMemberView>)

/** The non-empty groups of the `ACTIVE` [members]: owner, admins, then members, each sorted by name. */
fun spaceMemberGroups(members: List<SpaceMemberView>, names: Map<AccountId, String>): List<SpaceMemberGroup> {
    val active = members.filter { it.status == RoomMemberStatus.ACTIVE }
    return listOf(RoomMemberRole.OWNER, RoomMemberRole.ADMIN, RoomMemberRole.MEMBER)
        .map { role ->
            SpaceMemberGroup(
                role,
                active.filter { it.role == role }.sortedBy { names[it.accountId].orEmpty().lowercase() })
        }
        .filter { it.members.isNotEmpty() }
}

/**
 * The members of the open space, beside any of its rooms: grouped by role, each row opening the member's profile.
 * Membership follows the space, so there is nothing to add or manage here.
 */
@Composable
fun SpaceMembersPanel(
    members: List<SpaceMemberView>,
    accounts: Map<AccountId, AccountView>,
    localId: AccountId?,
    onOpenProfile: (AccountId) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val names = remember(accounts) { accounts.mapValues { it.value.displayName } }
    val groups = remember(members, names) { spaceMemberGroups(members, names) }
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
                item(key = "h-${group.role}") { SectionHeader(groupTitle(group)) }
                items(group.members, key = { "m:${it.accountId.id}" }) { member ->
                    MemberRow(
                        view = accounts[member.accountId],
                        id = member.accountId,
                        role = null,
                        isLocal = member.accountId == localId,
                        onClick = { onOpenProfile(member.accountId) },
                    )
                }
            }
        }
    }
}

@Composable
private fun groupTitle(group: SpaceMemberGroup): String = when (group.role) {
    RoomMemberRole.OWNER -> stringResource(Res.string.space_members_owner, group.members.size)
    RoomMemberRole.ADMIN -> stringResource(Res.string.space_members_admins, group.members.size)
    RoomMemberRole.MEMBER -> stringResource(Res.string.space_members_members, group.members.size)
}
