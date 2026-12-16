package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.screens.managespace.MemberPicker
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceMemberRules
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomMemberRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.space_leave
import yapyap.composeapp.generated.resources.space_leave_alone_body
import yapyap.composeapp.generated.resources.space_leave_body
import yapyap.composeapp.generated.resources.space_leave_owner_body
import yapyap.composeapp.generated.resources.space_leave_successor_clear
import yapyap.composeapp.generated.resources.space_leave_successor_hint
import yapyap.composeapp.generated.resources.space_leave_title

private val LEAVE_MAX_WIDTH = 442.dp

/**
 * Asks before the local account leaves [space]. A member confirms; the owner first picks the `ACTIVE` member who
 * takes over ([SpaceMemberRules.successors], a [MemberPicker]) and confirms only then, and an owner with no other
 * member is told to invite someone first and cannot leave. [onLeave] gets the chosen successor, null for a member.
 */
@Composable
fun LeaveSpaceDialog(
    space: SpaceListItem,
    accountNames: Map<AccountId, String>,
    onDismiss: () -> Unit,
    onLeave: (successor: AccountId?) -> Unit,
) {
    val name = space.details.name
    if (space.details.localRole != RoomMemberRole.OWNER) {
        ConfirmDialog(
            title = stringResource(Res.string.space_leave_title, name),
            body = stringResource(Res.string.space_leave_body),
            confirmLabel = stringResource(Res.string.space_leave),
            onConfirm = { onLeave(null) },
            onCancel = onDismiss,
        )
        return
    }
    val colors = yapColors
    val unknown = stringResource(Res.string.room_unknown_user)
    val successors = remember(space.details) { SpaceMemberRules.successors(space.details) }
    var chosen by remember { mutableStateOf<AccountId?>(null) }

    fun nameOf(id: AccountId) = accountNames[id] ?: unknown
    YapFormDialog(
        title = stringResource(Res.string.space_leave_title, name),
        maxContentWidth = LEAVE_MAX_WIDTH,
        confirmLabel = stringResource(Res.string.space_leave),
        confirmIcon = FontAwesomeIcons.Solid.SignOutAlt,
        confirmEnabled = chosen != null,
        onConfirm = { chosen?.let(onLeave) },
        onDismiss = onDismiss,
    ) {
        BasicText(
            stringResource(if (successors.isEmpty()) Res.string.space_leave_alone_body else Res.string.space_leave_owner_body),
            style = yapType.bodySm.copy(color = colors.textSubtle),
        )
        if (successors.isNotEmpty()) {
            val heir = chosen
            if (heir == null) {
                MemberPicker(
                    active = successors,
                    holders = emptySet(),
                    nameOf = ::nameOf,
                    enabled = true,
                    onPick = { chosen = it },
                    modifier = Modifier.padding(top = 12.dp),
                    placeholder = stringResource(Res.string.space_leave_successor_hint),
                )
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    YapAvatar(heir, nameOf(heir), size = 28.dp)
                    BasicText(
                        nameOf(heir),
                        style = yapType.bodyMd.copy(color = colors.textDefault),
                        modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    YapIconButton(
                        FontAwesomeIcons.Solid.Times,
                        stringResource(Res.string.space_leave_successor_clear),
                        { chosen = null },
                        size = 12.dp,
                    )
                }
            }
        }
    }
}
