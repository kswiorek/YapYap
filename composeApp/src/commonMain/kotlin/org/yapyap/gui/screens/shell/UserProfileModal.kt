package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.EllipsisH
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.StickyNote
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.state.RelationOption
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_more
import yapyap.composeapp.generated.resources.profile_editor_title
import yapyap.composeapp.generated.resources.room_self_title

private val ACTION_ICON_SIZE = 16.dp
private val ACTION_ICON_PADDING = 11.dp

/**
 * [account]'s profile as a modal; the local account gets a button that switches to the editor via [onEdit], any other
 * the things to do with it. [roles] are the custom roles the account holds in the space the profile was opened from,
 * shown as chips; [roomItems] are what the local account may do with it in the room it was opened from
 * ([roomMemberItems]), listed in the menu.
 */
@Composable
fun UserProfileModal(
    account: AccountView,
    isLocal: Boolean,
    onEdit: () -> Unit,
    /** Opens the account's own room from its own profile; null while there is none. */
    onOpenNotes: (() -> Unit)?,
    onDismiss: () -> Unit,
    roles: List<SpaceRoleView> = emptyList(),
    roomItems: List<ContextMenuItem> = emptyList(),
) {
    val actions = LocalAccountActions.current
    ProfileModalFrame(onDismiss) { cardColor ->
        ProfileHeader(account, ringColor = cardColor, bannerShape = RectangleShape)
        ProfileDetails(
            account,
            Modifier.padding(top = 8.dp),
            actions = {
                if (!isLocal && actions != null) {
                    ProfileActions(account.accountId, actions, roomItems, onDismiss, Modifier.padding(top = 16.dp))
                }
                if (isLocal && !LocalReadOnly.current) {
                    YapButton(
                        stringResource(Res.string.profile_editor_title),
                        onClick = onEdit,
                        variant = YapButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                        icon = FontAwesomeIcons.Solid.Pen,
                    )
                }
                if (isLocal && onOpenNotes != null) {
                    YapButton(
                        stringResource(Res.string.room_self_title),
                        onClick = onOpenNotes,
                        variant = YapButtonVariant.Secondary,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        icon = FontAwesomeIcons.Solid.StickyNote,
                    )
                }
            },
        )
        if (roles.isNotEmpty()) {
            SpaceRoleChips(roles, Modifier.padding(horizontal = PROFILE_CONTENT_INSET).padding(top = 16.dp))
        }
    }
}

/**
 * The things to do with another account in one row: message it, change the relation (an icon, but a labelled Accept
 * for a request that waits for an answer), and a menu with the [roomItems] and Block or Unblock.
 */
@Composable
private fun ProfileActions(
    account: AccountId,
    actions: AccountActions,
    roomItems: List<ContextMenuItem>,
    onDismiss: () -> Unit,
    modifier: Modifier,
) {
    val message = messageItem(account, actions)
    val relation = relationItem(account, actions)
    val accept = currentRelationOption(account, actions) == RelationOption.Accept
    val block = blockItem(account, actions)
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ItemButton(
            ContextMenuItem(message.icon, message.label) {
                onDismiss()
                message.onClick()
            },
            Modifier.weight(1f),
            variant = YapButtonVariant.Primary,
        )
        if (relation != null) {
            if (accept) {
                ItemButton(relation, Modifier.weight(1f))
            } else {
                ActionIcon(relation.icon, relation.label, relation.onClick, enabled = relation.enabled)
            }
        }
        val menu = if (roomItems.isEmpty()) listOf(block) else roomItems + null + block
        YapActionMenuArea(menu) { open ->
            ActionIcon(FontAwesomeIcons.Solid.EllipsisH, stringResource(Res.string.desc_more), open)
        }
    }
}

/** An icon as a square button of a [YapButton]'s height and Secondary background. */
@Composable
private fun ActionIcon(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true) {
    YapIconButton(
        icon,
        label,
        onClick,
        Modifier.clip(RoundedCornerShape(YapRadius.sm)).background(yapColors.modSubtle),
        size = ACTION_ICON_SIZE,
        padding = ACTION_ICON_PADDING,
        enabled = enabled,
    )
}
