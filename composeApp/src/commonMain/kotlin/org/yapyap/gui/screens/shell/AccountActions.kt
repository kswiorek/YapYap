package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.Comment
import compose.icons.fontawesomeicons.solid.Undo
import compose.icons.fontawesomeicons.solid.User
import compose.icons.fontawesomeicons.solid.UserCheck
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserPlus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.YapActionList
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.FriendsController
import org.yapyap.gui.state.RelationOption
import org.yapyap.gui.state.relationOption
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_add_friend
import yapyap.composeapp.generated.resources.account_add_friend_later
import yapyap.composeapp.generated.resources.account_block
import yapyap.composeapp.generated.resources.account_accept_request
import yapyap.composeapp.generated.resources.account_message
import yapyap.composeapp.generated.resources.account_profile
import yapyap.composeapp.generated.resources.account_remove_friend
import yapyap.composeapp.generated.resources.account_unblock
import yapyap.composeapp.generated.resources.account_withdraw_request
import kotlin.math.roundToInt
import kotlin.time.Clock

/**
 * What a menu, a profile or the friends home may do with another account: open its profile, message it, change the
 * relation with it through [friends], block it (the shell asks for confirmation first) or unblock it.
 */
class AccountActions(
    val friends: FriendsController,
    val localId: AccountId?,
    val onProfile: (AccountId) -> Unit,
    val onMessage: (AccountId) -> Unit,
    val onBlock: (AccountId) -> Unit,
)

val LocalAccountActions = staticCompositionLocalOf<AccountActions?> { null }

/**
 * The one mapping of the relation with [account] to a control: Add friend, Accept, Withdraw or Remove friend (or the
 * disabled Add friend of a cooldown); null for a blocked account, which only offers [blockItem]'s Unblock. Menus show
 * the item as a row, [ItemButton] renders it as a button.
 */
@Composable
fun relationItem(account: AccountId, actions: AccountActions): ContextMenuItem? {
    val relations by actions.friends.relations.collectAsState()
    val readOnly = LocalReadOnly.current
    val friends = actions.friends
    return when (val option = relationOption(relations, account, remember { Clock.System.now() })) {
        null -> null
        RelationOption.AddFriend -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserPlus, stringResource(Res.string.account_add_friend), enabled = !readOnly,
        ) { friends.request(account) }

        is RelationOption.AddFriendLater -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserPlus,
            stringResource(Res.string.account_add_friend_later, dateText(option.at)),
            enabled = false,
        ) { }

        RelationOption.Accept -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserCheck, stringResource(Res.string.account_accept_request), enabled = !readOnly,
        ) { friends.request(account) }

        RelationOption.Withdraw -> ContextMenuItem(
            FontAwesomeIcons.Solid.Undo, stringResource(Res.string.account_withdraw_request), enabled = !readOnly,
        ) { friends.withdraw(account) }

        RelationOption.RemoveFriend -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserMinus, stringResource(Res.string.account_remove_friend), enabled = !readOnly,
        ) { friends.removeFriend(account) }
    }
}

/** Unblock for a blocked [account], Block (after the shell's confirmation) for any other. */
@Composable
fun blockItem(account: AccountId, actions: AccountActions): ContextMenuItem {
    val relations by actions.friends.relations.collectAsState()
    val readOnly = LocalReadOnly.current
    return if (account in relations.blocked) {
        ContextMenuItem(FontAwesomeIcons.Solid.Ban, stringResource(Res.string.account_unblock), enabled = !readOnly) {
            actions.friends.unblock(account)
        }
    } else {
        ContextMenuItem(
            FontAwesomeIcons.Solid.Ban, stringResource(Res.string.account_block), danger = true, enabled = !readOnly,
        ) { actions.onBlock(account) }
    }
}

/** The Message item of [account]. */
@Composable
fun messageItem(account: AccountId, actions: AccountActions): ContextMenuItem =
    ContextMenuItem(FontAwesomeIcons.Solid.Comment, stringResource(Res.string.account_message)) {
        actions.onMessage(account)
    }

/**
 * [item] as a button: a danger item is a Danger button, any other a [variant] one. [compact] is the dense inline-row
 * size; touch targets are always at least 48 dp. The icon shows when [showIcon].
 */
@Composable
fun ItemButton(
    item: ContextMenuItem,
    modifier: Modifier = Modifier,
    variant: YapButtonVariant = YapButtonVariant.Secondary,
    compact: Boolean = false,
    showIcon: Boolean = true,
) {
    val touch = touchInput()
    YapButton(
        item.label,
        item.onClick,
        modifier = modifier.defaultMinSize(minHeight = if (touch) 48.dp else 0.dp),
        variant = if (item.danger) YapButtonVariant.Danger else variant,
        enabled = item.enabled,
        compact = compact && !touch,
        icon = item.icon.takeIf { showIcon },
    )
}

/**
 * The menu of [account] for the shell's [actions]: Profile, Message, the relation action, then Block or Unblock. The
 * local account only offers its profile. [extra] rows follow, after a divider.
 */
@Composable
fun accountMenuItems(
    account: AccountId,
    actions: AccountActions,
    extra: List<ContextMenuItem> = emptyList(),
): List<ContextMenuItem?> {
    val profile = ContextMenuItem(FontAwesomeIcons.Solid.User, stringResource(Res.string.account_profile)) {
        actions.onProfile(account)
    }
    val message = messageItem(account, actions)
    val relation = relationItem(account, actions)
    val block = blockItem(account, actions)
    return buildList {
        add(profile)
        if (account != actions.localId) {
            add(message)
            relation?.let(::add)
            add(null)
            add(block)
        }
        if (extra.isNotEmpty()) {
            add(null)
            addAll(extra)
        }
    }
}

/**
 * Wraps [content] so that a right-click (a long press on touch) opens [account]'s menu: the shell's actions (none
 * without a shell, and then nothing opens), then the [extra] rows. A press the content takes itself still reaches it.
 */
@Composable
fun AccountMenuArea(
    account: AccountId,
    modifier: Modifier = Modifier,
    extra: List<ContextMenuItem> = emptyList(),
    content: @Composable () -> Unit,
) {
    val actions = LocalAccountActions.current
    if (actions == null) {
        Box(modifier) { content() }
        return
    }
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    val openSheet = LocalOpenSheet.current
    val items = accountMenuItems(account, actions, extra)
    val currentItems by rememberUpdatedState(items)
    Box(
        modifier
            .onSecondaryPress { position ->
                menuAt = IntOffset(position.x.roundToInt(), position.y.roundToInt())
                true
            }
            .then(
                if (touchInput()) {
                    Modifier.onTouchLongPress(Unit) {
                        openSheet { dismiss -> YapActionList(currentItems, dismiss) }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        content()
        menuAt?.let { at -> YapContextMenu(offset = at, items = items, onDismiss = { menuAt = null }) }
    }
}
