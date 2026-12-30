package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ArrowLeft
import compose.icons.fontawesomeicons.solid.CommentDots
import compose.icons.fontawesomeicons.solid.EllipsisV
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.StatusAvatar
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapActionMenuArea
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.yapTouchTarget
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ShownStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_close_view
import yapyap.composeapp.generated.resources.desc_leave_room
import yapyap.composeapp.generated.resources.desc_members
import yapyap.composeapp.generated.resources.desc_more
import yapyap.composeapp.generated.resources.desc_pinned
import yapyap.composeapp.generated.resources.desc_search
import yapyap.composeapp.generated.resources.desc_threads
import yapyap.composeapp.generated.resources.search_placeholder

private val HEADER_ICON_SIZE = 20.dp
private val SEARCH_WIDTH = 152.dp

/** On a Compact window the header is as tall as the top bar and its buttons are touch targets. */
private val COMPACT_HEIGHT = 56.dp
private val COMPACT_ICON_PADDING = 14.dp

private val PICTURE = 28.dp

/** Whom a DM is with, or the account itself in its own room: [status] is null while it is not known, or not said. */
class HeaderPerson(val account: AccountId, val status: ShownStatus?)

/** One header action, defined once and drawn inline in the full header or in Compact's inline/More layout. */
private class ChatHeaderAction(
    val icon: ImageVector,
    val description: String,
    val selected: Boolean = false,
    val danger: Boolean = false,
    val onClick: () -> Unit,
) {
    fun menuItem(): ContextMenuItem = ContextMenuItem(icon, description, danger = danger, onClick = onClick)
}

private class ChatHeaderActions(
    val threads: ChatHeaderAction,
    val pinned: ChatHeaderAction,
    val members: ChatHeaderAction?,
    val search: ChatHeaderAction?,
    val leave: ChatHeaderAction?,
    val close: ChatHeaderAction,
)

/**
 * The fixed 49 dp bar above the messages, laid out like Discord's channel header: the room title (in a DM after the
 * person's picture and presence), then the call
 * button (when the room can be called), threads, pinned messages and members (the open panel's button is lit), the
 * search field, and finally leave and close. With [onBack] (the chat stacked over the room list, on Compact and
 * Medium windows) a back button leads, search is a button and there is no close. A Compact window has room for 48 dp
 * buttons only: back, the call, search and members, and More, whose sheet holds threads, pinned messages and leave.
 */
@Composable
fun ChatHeader(
    title: String,
    /** The title is the members' names of an unnamed group room ([RoomTitle]). */
    memberTitled: Boolean,
    /** The other person of a DM, or the account itself in its own room, whose picture leads the title; else null. */
    person: HeaderPerson?,
    activePanel: SidePanelKind?,
    onOpenThreads: () -> Unit,
    onOpenPinned: () -> Unit,
    /** Opens the members; null hides the button (the account's own room). */
    onOpenMembers: (() -> Unit)?,
    onOpenSearch: () -> Unit,
    /** Leaves the room; null hides the button (a room of a space is left by leaving the space). */
    onLeave: (() -> Unit)?,
    onCloseView: () -> Unit,
    modifier: Modifier = Modifier,
    /** Starts or joins the room's call; null hides the button (no calls here, or already in this one). */
    onStartCall: (() -> Unit)? = null,
    /** Returns to the room list; null when the list is beside the chat. */
    onBack: (() -> Unit)? = null,
    /** Whether the chat is as narrow as a phone's beside other panes: the rarer actions then go behind More. */
    narrow: Boolean = false,
) {
    val colors = yapColors
    val actions = ChatHeaderActions(
        threads = ChatHeaderAction(
            FontAwesomeIcons.Solid.CommentDots,
            stringResource(Res.string.desc_threads),
            selected = activePanel == SidePanelKind.Threads,
            onClick = onOpenThreads,
        ),
        pinned = ChatHeaderAction(
            FontAwesomeIcons.Solid.Thumbtack,
            stringResource(Res.string.desc_pinned),
            selected = activePanel == SidePanelKind.Pinned,
            onClick = onOpenPinned,
        ),
        members = onOpenMembers?.let {
            ChatHeaderAction(
                FontAwesomeIcons.Solid.Users,
                stringResource(Res.string.desc_members),
                selected = activePanel == SidePanelKind.Members,
                onClick = it,
            )
        },
        search = if (LocalCapabilities.current.search) {
            ChatHeaderAction(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.desc_search),
                selected = activePanel == SidePanelKind.Search,
                onClick = onOpenSearch,
            )
        } else {
            null
        },
        leave = onLeave?.let {
            ChatHeaderAction(
                FontAwesomeIcons.Solid.SignOutAlt,
                stringResource(Res.string.desc_leave_room),
                danger = true,
                onClick = it,
            )
        },
        close = ChatHeaderAction(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.desc_close_view),
            onClick = onCloseView,
        ),
    )
    if (narrow || LocalWidthClass.current == WidthClass.Compact && onBack != null) {
        ShortChatHeader(title, memberTitled, person, actions, onStartCall, onBack, modifier)
        return
    }
    Row(
        modifier.fillMaxWidth().height(49.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onBack?.let {
            YapIconButton(
                FontAwesomeIcons.Solid.ArrowLeft,
                stringResource(Res.string.desc_back),
                it,
                size = HEADER_ICON_SIZE,
            )
            Spacer(Modifier.width(4.dp))
        }
        person?.let { PersonPicture(it, title) }
        RoomTitle(
            title,
            memberTitled,
            yapType.bodyMdMedium.copy(color = colors.textStrong),
            Modifier.weight(1f),
        )
        onStartCall?.let { StartCallButton(it) }
        HeaderActionButton(actions.threads)
        HeaderActionButton(actions.pinned)
        actions.members?.let { HeaderActionButton(it) }
        actions.search?.let { search ->
            if (onBack == null) {
                Spacer(Modifier.width(4.dp))
                SearchEntry(search.selected, search.onClick)
            } else {
                HeaderActionButton(search)
            }
        }
        if (onBack == null) {
            Spacer(Modifier.width(8.dp))
            Box(Modifier.width(1.dp).height(20.dp).background(colors.borderNormal))
            Spacer(Modifier.width(8.dp))
        }
        actions.leave?.let { HeaderActionButton(it) }
        if (onBack == null) HeaderActionButton(actions.close)
    }
}

@Composable
private fun PersonPicture(person: HeaderPerson, name: String) {
    StatusAvatar(person.account, name, person.status, PICTURE, dotSize = 10.dp)
    Spacer(Modifier.width(8.dp))
}

@Composable
private fun HeaderActionButton(action: ChatHeaderAction, padding: Dp = 6.dp) {
    val colors = yapColors
    val tint = when {
        action.danger -> colors.danger
        action.selected -> colors.textStrong
        else -> colors.iconDefault
    }
    YapIconButton(
        action.icon,
        action.description,
        action.onClick,
        size = HEADER_ICON_SIZE,
        tint = tint,
        padding = padding,
    )
}

/** Discord-style search pill: opens the search panel, where the query is typed. */
@Composable
private fun SearchEntry(active: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val label = stringResource(Res.string.desc_search)
    Row(
        Modifier.yapTouchTarget().width(SEARCH_WIDTH).height(28.dp)
            .clip(RoundedCornerShape(YapRadius.xs))
            .background(if (active) colors.modActive else colors.bgApp)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            stringResource(Res.string.search_placeholder),
            style = yapType.bodySm.copy(color = colors.textPlaceholder),
            modifier = Modifier.weight(1f),
            maxLines = 1,
        )
        Icon(FontAwesomeIcons.Solid.Search, label, Modifier.width(14.dp).height(14.dp), colors.iconMuted)
    }
}

/**
 * The chat header where there is little width: [ChatHeader]'s actions with the rarer ones behind More. On a Compact
 * window its buttons are 48 dp. Without [onBack] (beside a call) More closes the view too.
 */
@Composable
private fun ShortChatHeader(
    title: String,
    memberTitled: Boolean,
    person: HeaderPerson?,
    actions: ChatHeaderActions,
    onStartCall: (() -> Unit)?,
    onBack: (() -> Unit)?,
    modifier: Modifier,
) {
    val colors = yapColors
    val compact = LocalWidthClass.current == WidthClass.Compact
    val padding = if (compact) COMPACT_ICON_PADDING else 6.dp
    val menu = buildList {
        add(actions.threads.menuItem())
        add(actions.pinned.menuItem())
        actions.leave?.let {
            add(null)
            add(it.menuItem())
        }
        if (onBack == null) add(actions.close.menuItem())
    }
    Row(
        modifier.fillMaxWidth().height(if (compact) COMPACT_HEIGHT else 49.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onBack?.let {
            YapIconButton(
                FontAwesomeIcons.Solid.ArrowLeft,
                stringResource(Res.string.desc_back),
                it,
                size = HEADER_ICON_SIZE,
                padding = padding,
            )
        }
        Spacer(Modifier.width(if (onBack == null) 8.dp else 4.dp))
        person?.let { PersonPicture(it, title) }
        RoomTitle(
            title,
            memberTitled,
            (if (compact) yapType.headingMd else yapType.bodyMdMedium).copy(color = colors.textStrong),
            Modifier.weight(1f),
        )
        onStartCall?.let { StartCallButton(it, padding = padding) }
        actions.search?.let { HeaderActionButton(it, padding = padding) }
        actions.members?.let { HeaderActionButton(it, padding = padding) }
        YapActionMenuArea(items = menu, enabled = menu.isNotEmpty()) { openMenu ->
            YapIconButton(
                FontAwesomeIcons.Solid.EllipsisV,
                stringResource(Res.string.desc_more),
                openMenu,
                size = HEADER_ICON_SIZE,
                padding = padding,
            )
        }
    }
}
