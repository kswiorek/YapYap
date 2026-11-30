package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bars
import compose.icons.fontawesomeicons.solid.SignOutAlt
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_view
import yapyap.composeapp.generated.resources.desc_leave_room
import yapyap.composeapp.generated.resources.desc_members

/** The fixed 49 dp bar above the messages: room title and the members, leave and close buttons. */
@Composable
fun ChatHeader(
    title: String,
    onOpenMembers: () -> Unit,
    onLeave: () -> Unit,
    onCloseView: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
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
        YapIconButton(FontAwesomeIcons.Solid.Bars, stringResource(Res.string.desc_members), onOpenMembers)
        YapIconButton(
            FontAwesomeIcons.Solid.SignOutAlt,
            stringResource(Res.string.desc_leave_room),
            onLeave,
            tint = colors.danger,
        )
        YapIconButton(FontAwesomeIcons.Solid.Times, stringResource(Res.string.desc_close_view), onCloseView)
    }
}
