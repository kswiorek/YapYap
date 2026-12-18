package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.remember
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.Comment
import compose.icons.fontawesomeicons.solid.Undo
import compose.icons.fontawesomeicons.solid.UserCheck
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserPlus
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.RelationOption
import org.yapyap.gui.state.relationOption
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.account_accept_request
import yapyap.composeapp.generated.resources.account_add_friend
import yapyap.composeapp.generated.resources.account_add_friend_later
import yapyap.composeapp.generated.resources.account_block
import yapyap.composeapp.generated.resources.account_message
import yapyap.composeapp.generated.resources.account_remove_friend
import yapyap.composeapp.generated.resources.account_unblock
import yapyap.composeapp.generated.resources.account_withdraw_request
import kotlin.time.Clock
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Pen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.profile_editor_title

/**
 * [account]'s profile as a modal; the local account also gets a button that switches to the editor via [onEdit].
 * [roles] are the custom roles the account holds in the space the profile was opened from, shown as chips.
 */
@Composable
fun UserProfileModal(
    account: AccountView,
    isLocal: Boolean,
    onEdit: () -> Unit,
    onDismiss: () -> Unit,
    roles: List<SpaceRoleView> = emptyList(),
) {
    val actions = LocalAccountActions.current
    ProfileModalFrame(onDismiss) {
        ProfileHeader(account, ringColor = yapColors.bgSurface)
        ProfileDetails(account, Modifier.padding(top = 8.dp))
        if (roles.isNotEmpty()) SpaceRoleChips(
            roles,
            Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)
        )
        if (!isLocal && actions != null) {
            ProfileActions(account.accountId, actions, onDismiss, Modifier.padding(start = 12.dp, end = 12.dp, top = 16.dp))
        }
        if (isLocal && !LocalReadOnly.current) {
            YapButton(
                stringResource(Res.string.profile_editor_title),
                onClick = onEdit,
                variant = YapButtonVariant.Secondary,
                modifier = Modifier.padding(start = 12.dp, top = 16.dp),
                icon = FontAwesomeIcons.Solid.Pen,
            )
        }
    }
}

/** The things to do with another account, as buttons: message it, change the relation, block or unblock it. */
@Composable
private fun ProfileActions(account: AccountId, actions: AccountActions, onDismiss: () -> Unit, modifier: Modifier) {
    val readOnly = LocalReadOnly.current
    val touch = touchInput()
    val height = Modifier.defaultMinSize(minHeight = if (touch) 48.dp else 0.dp)
    val relation = relationOption(actions.relations, account, remember { Clock.System.now() })
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        YapButton(
            stringResource(Res.string.account_message),
            onClick = {
                onDismiss()
                actions.onMessage(account)
            },
            modifier = height,
            icon = FontAwesomeIcons.Solid.Comment,
        )
        when (relation) {
            null -> Unit
            RelationOption.AddFriend -> YapButton(
                stringResource(Res.string.account_add_friend), { actions.onRequest(account) }, height,
                YapButtonVariant.Secondary, enabled = !readOnly, icon = FontAwesomeIcons.Solid.UserPlus,
            )

            is RelationOption.AddFriendLater -> YapButton(
                stringResource(Res.string.account_add_friend_later, dateText(relation.at)), { }, height,
                YapButtonVariant.Secondary, enabled = false, icon = FontAwesomeIcons.Solid.UserPlus,
            )

            RelationOption.Accept -> YapButton(
                stringResource(Res.string.account_accept_request), { actions.onRequest(account) }, height,
                YapButtonVariant.Secondary, enabled = !readOnly, icon = FontAwesomeIcons.Solid.UserCheck,
            )

            RelationOption.Withdraw -> YapButton(
                stringResource(Res.string.account_withdraw_request), { actions.onWithdraw(account) }, height,
                YapButtonVariant.Secondary, enabled = !readOnly, icon = FontAwesomeIcons.Solid.Undo,
            )

            RelationOption.RemoveFriend -> YapButton(
                stringResource(Res.string.account_remove_friend), { actions.onRemoveFriend(account) }, height,
                YapButtonVariant.Secondary, enabled = !readOnly, icon = FontAwesomeIcons.Solid.UserMinus,
            )
        }
        if (account in actions.relations.blocked) {
            YapButton(
                stringResource(Res.string.account_unblock), { actions.onUnblock(account) }, height,
                YapButtonVariant.Secondary, enabled = !readOnly, icon = FontAwesomeIcons.Solid.Ban,
            )
        } else {
            YapButton(
                stringResource(Res.string.account_block), { actions.onBlock(account) }, height,
                YapButtonVariant.Danger, enabled = !readOnly, icon = FontAwesomeIcons.Solid.Ban,
            )
        }
    }
}
