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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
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
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapActionList
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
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

/**
 * The fixed 49 dp bar above the messages, laid out like Discord's channel header: the room title, then the call
 * button (when the room can be called), threads, pinned messages and members (the open panel's button is lit), the
 * search field, and finally leave and close. With [onBack] (the chat stacked over the room list, on Compact and
 * Medium windows) a back button leads, search is a button and there is no close. A Compact window has room for 48 dp
 * buttons only: back, the call, search and members, and More, whose sheet holds threads, pinned messages and leave.
 */
@Composable
fun ChatHeader(
    title: String,
    activePanel: SidePanelKind?,
    onOpenThreads: () -> Unit,
    onOpenPinned: () -> Unit,
    onOpenMembers: () -> Unit,
    onOpenSearch: () -> Unit,
    /** Leaves the room; null hides the button (a room of a space is left by leaving the space). */
    onLeave: (() -> Unit)?,
    onCloseView: () -> Unit,
    modifier: Modifier = Modifier,
    /** Starts or joins the room's call; null hides the button (no calls here, or already in this one). */
    onStartCall: (() -> Unit)? = null,
    /** Returns to the room list; null when the list is beside the chat. */
    onBack: (() -> Unit)? = null,
) {
    val colors = yapColors
    if (LocalWidthClass.current == WidthClass.Compact && onBack != null) {
        CompactChatHeader(
            title, onOpenThreads, onOpenPinned, onOpenMembers, onOpenSearch, onLeave, onStartCall, onBack, modifier,
        )
        return
    }
    fun tint(kind: SidePanelKind) = if (activePanel == kind) colors.textStrong else colors.iconDefault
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
        BasicText(
            title,
            style = yapType.bodyMdMedium.copy(color = colors.textStrong),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        onStartCall?.let { StartCallButton(it) }
        YapIconButton(
            FontAwesomeIcons.Solid.CommentDots,
            stringResource(Res.string.desc_threads),
            onOpenThreads,
            size = HEADER_ICON_SIZE,
            tint = tint(SidePanelKind.Threads),
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Thumbtack,
            stringResource(Res.string.desc_pinned),
            onOpenPinned,
            size = HEADER_ICON_SIZE,
            tint = tint(SidePanelKind.Pinned),
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Users,
            stringResource(Res.string.desc_members),
            onOpenMembers,
            size = HEADER_ICON_SIZE,
            tint = tint(SidePanelKind.Members),
        )
        if (LocalCapabilities.current.search) {
            if (onBack == null) {
                Spacer(Modifier.width(4.dp))
                SearchEntry(activePanel == SidePanelKind.Search, onOpenSearch)
            } else {
                YapIconButton(
                    FontAwesomeIcons.Solid.Search,
                    stringResource(Res.string.desc_search),
                    onOpenSearch,
                    size = HEADER_ICON_SIZE,
                    tint = tint(SidePanelKind.Search),
                )
            }
        }
        if (onBack == null) {
            Spacer(Modifier.width(8.dp))
            Box(Modifier.width(1.dp).height(20.dp).background(colors.borderNormal))
            Spacer(Modifier.width(8.dp))
        }
        onLeave?.let {
            YapIconButton(
                FontAwesomeIcons.Solid.SignOutAlt,
                stringResource(Res.string.desc_leave_room),
                it,
                size = HEADER_ICON_SIZE,
                tint = colors.danger,
            )
        }
        if (onBack == null) {
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.desc_close_view),
                onCloseView,
                size = HEADER_ICON_SIZE,
            )
        }
    }
}

/** Discord-style search pill: opens the search panel, where the query is typed. */
@Composable
private fun SearchEntry(active: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val label = stringResource(Res.string.desc_search)
    Row(
        Modifier.width(SEARCH_WIDTH).height(28.dp)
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

/** The chat header of a Compact window: [ChatHeader]'s actions in 48 dp buttons, the rarer ones behind More. */
@Composable
private fun CompactChatHeader(
    title: String,
    onOpenThreads: () -> Unit,
    onOpenPinned: () -> Unit,
    onOpenMembers: () -> Unit,
    onOpenSearch: () -> Unit,
    onLeave: (() -> Unit)?,
    onStartCall: (() -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val colors = yapColors
    val openSheet = LocalOpenSheet.current
    Row(
        modifier.fillMaxWidth().height(COMPACT_HEIGHT).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        YapIconButton(
            FontAwesomeIcons.Solid.ArrowLeft,
            stringResource(Res.string.desc_back),
            onBack,
            size = HEADER_ICON_SIZE,
            padding = COMPACT_ICON_PADDING,
        )
        BasicText(
            title,
            style = yapType.headingMd.copy(color = colors.textStrong),
            modifier = Modifier.weight(1f).padding(start = 4.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        onStartCall?.let { StartCallButton(it, padding = COMPACT_ICON_PADDING) }
        if (LocalCapabilities.current.search) {
            YapIconButton(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.desc_search),
                onOpenSearch,
                size = HEADER_ICON_SIZE,
                padding = COMPACT_ICON_PADDING,
            )
        }
        YapIconButton(
            FontAwesomeIcons.Solid.Users,
            stringResource(Res.string.desc_members),
            onOpenMembers,
            size = HEADER_ICON_SIZE,
            padding = COMPACT_ICON_PADDING,
        )
        YapIconButton(
            FontAwesomeIcons.Solid.EllipsisV,
            stringResource(Res.string.desc_more),
            {
                openSheet { dismiss ->
                    YapActionList(
                        buildList {
                            add(
                                ContextMenuItem(
                                    FontAwesomeIcons.Solid.CommentDots,
                                    stringResource(Res.string.desc_threads),
                                ) { onOpenThreads() },
                            )
                            add(
                                ContextMenuItem(FontAwesomeIcons.Solid.Thumbtack, stringResource(Res.string.desc_pinned)) {
                                    onOpenPinned()
                                },
                            )
                            onLeave?.let {
                                add(null)
                                add(
                                    ContextMenuItem(
                                        FontAwesomeIcons.Solid.SignOutAlt,
                                        stringResource(Res.string.desc_leave_room),
                                        danger = true,
                                        onClick = it,
                                    ),
                                )
                            }
                        },
                        dismiss,
                    )
                }
            },
            size = HEADER_ICON_SIZE,
            padding = COMPACT_ICON_PADDING,
        )
    }
}
