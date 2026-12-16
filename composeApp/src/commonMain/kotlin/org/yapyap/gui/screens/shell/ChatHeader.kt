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
import compose.icons.fontawesomeicons.solid.CommentDots
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_view
import yapyap.composeapp.generated.resources.desc_leave_room
import yapyap.composeapp.generated.resources.desc_members
import yapyap.composeapp.generated.resources.desc_pinned
import yapyap.composeapp.generated.resources.desc_search
import yapyap.composeapp.generated.resources.desc_threads
import yapyap.composeapp.generated.resources.search_placeholder

private val HEADER_ICON_SIZE = 20.dp
private val SEARCH_WIDTH = 152.dp

/**
 * The fixed 49 dp bar above the messages, laid out like Discord's channel header: the room title,
 * then the call button (when the room can be called), threads, pinned messages and members (the open panel's button is lit), the search field,
 * and finally leave and close.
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
) {
    val colors = yapColors
    fun tint(kind: SidePanelKind) = if (activePanel == kind) colors.textStrong else colors.iconDefault
    Row(
        modifier.fillMaxWidth().height(49.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
            Spacer(Modifier.width(4.dp))
            SearchEntry(activePanel == SidePanelKind.Search, onOpenSearch)
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.width(1.dp).height(20.dp).background(colors.borderNormal))
        Spacer(Modifier.width(8.dp))
        onLeave?.let {
            YapIconButton(
                FontAwesomeIcons.Solid.SignOutAlt,
                stringResource(Res.string.desc_leave_room),
                it,
                size = HEADER_ICON_SIZE,
                tint = colors.danger,
            )
        }
        YapIconButton(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.desc_close_view),
            onCloseView,
            size = HEADER_ICON_SIZE,
        )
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
