package org.yapyap.gui.screens.shell

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.Comment
import compose.icons.fontawesomeicons.solid.Undo
import compose.icons.fontawesomeicons.solid.User
import compose.icons.fontawesomeicons.solid.UserCheck
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserPlus
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.YapActionList
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.RelationOption
import org.yapyap.gui.state.relationOption
import org.yapyap.orchestrator.runtime.friend.Relations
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
import yapyap.composeapp.generated.resources.friends_date
import kotlin.math.roundToInt
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What a menu or a profile may do with another account: open its profile, message it, change the relation with it,
 * block or unblock it. The shell builds one over the live [relations]; the block asks for confirmation first.
 */
class AccountActions(
    val relations: Relations,
    val localId: AccountId?,
    val onProfile: (AccountId) -> Unit,
    val onMessage: (AccountId) -> Unit,
    val onRequest: (AccountId) -> Unit,
    val onWithdraw: (AccountId) -> Unit,
    val onRemoveFriend: (AccountId) -> Unit,
    val onBlock: (AccountId) -> Unit,
    val onUnblock: (AccountId) -> Unit,
)

val LocalAccountActions = staticCompositionLocalOf<AccountActions?> { null }

/** "18 March 2027": a date for a notice of a person's decision. */
@Composable
fun dateText(at: Instant): String {
    val local = at.toLocalDateTime(TimeZone.currentSystemDefault())
    return stringResource(Res.string.friends_date, local.day, stringResource(monthRes(local.month)), local.year)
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
    val readOnly = LocalReadOnly.current
    val relation = relationOption(actions.relations, account, remember { Clock.System.now() })
    val relationItem = when (relation) {
        null -> null
        RelationOption.AddFriend -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserPlus, stringResource(Res.string.account_add_friend), enabled = !readOnly,
        ) { actions.onRequest(account) }

        is RelationOption.AddFriendLater -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserPlus,
            stringResource(Res.string.account_add_friend_later, dateText(relation.at)),
            enabled = false,
        ) { }

        RelationOption.Accept -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserCheck, stringResource(Res.string.account_accept_request), enabled = !readOnly,
        ) { actions.onRequest(account) }

        RelationOption.Withdraw -> ContextMenuItem(
            FontAwesomeIcons.Solid.Undo, stringResource(Res.string.account_withdraw_request), enabled = !readOnly,
        ) { actions.onWithdraw(account) }

        RelationOption.RemoveFriend -> ContextMenuItem(
            FontAwesomeIcons.Solid.UserMinus, stringResource(Res.string.account_remove_friend), enabled = !readOnly,
        ) { actions.onRemoveFriend(account) }
    }
    if (account == actions.localId) {
        return buildList {
            add(profile)
            if (extra.isNotEmpty()) {
                add(null)
                addAll(extra)
            }
        }
    }
    val blocked = account in actions.relations.blocked
    return buildList {
        add(profile)
        add(ContextMenuItem(FontAwesomeIcons.Solid.Comment, stringResource(Res.string.account_message)) {
            actions.onMessage(account)
        })
        relationItem?.let(::add)
        add(null)
        add(
            if (blocked) {
                ContextMenuItem(FontAwesomeIcons.Solid.Ban, stringResource(Res.string.account_unblock), enabled = !readOnly) {
                    actions.onUnblock(account)
                }
            } else {
                ContextMenuItem(
                    FontAwesomeIcons.Solid.Ban, stringResource(Res.string.account_block), danger = true, enabled = !readOnly,
                ) { actions.onBlock(account) }
            },
        )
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
                    Modifier.onTouchLongPress {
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

/** Calls [onLongPress] on a touch long-press that nothing below took; the rest of that gesture is consumed. */
private fun Modifier.onTouchLongPress(onLongPress: () -> Unit): Modifier = pointerInput(onLongPress) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
        if (down.type != PointerType.Touch || awaitLongPressOrCancellation(down.id) == null) return@awaitEachGesture
        onLongPress()
        do {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            event.changes.forEach { it.consume() }
        } while (event.changes.any { it.pressed })
    }
}
