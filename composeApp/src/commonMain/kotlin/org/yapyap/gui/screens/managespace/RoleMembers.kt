package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.state.RoleDraft
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.space_role_members
import yapyap.composeapp.generated.resources.space_role_unassign

/**
 * The `ACTIVE` members holding the custom [role] in [draft], each with a button that takes it away, and a
 * [MemberPicker] to give it to the others. Both only change the draft.
 */
@Composable
internal fun RoleMembers(
    role: RoleDraft,
    draft: SpaceDraft,
    accountNames: Map<AccountId, String>,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
) {
    val colors = yapColors
    val unknown = stringResource(Res.string.room_unknown_user)
    val active = remember(draft.baseline) {
        draft.baseline.members.filter { it.status == RoomMemberStatus.ACTIVE }.map { it.accountId }
    }

    fun nameOf(id: AccountId) = accountNames[id] ?: unknown
    val holders = active.filter { it in role.holders }.sortedBy { nameOf(it).lowercase() }
    PaneTitle(stringResource(Res.string.space_role_members, holders.size))
    holders.forEach { member ->
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            YapAvatar(member, nameOf(member), size = 24.dp)
            BasicText(
                nameOf(member),
                style = yapType.bodyMd.copy(color = colors.textDefault),
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.space_role_unassign),
                { onDraft(draft.withHolder(role.roleId, member, held = false)) },
                size = 12.dp,
                enabled = enabled,
            )
        }
    }
    MemberPicker(
        active = active,
        holders = role.holders,
        nameOf = ::nameOf,
        enabled = enabled,
        onPick = { onDraft(draft.withHolder(role.roleId, it, held = true)) },
        modifier = Modifier.padding(top = 8.dp),
    )
}
