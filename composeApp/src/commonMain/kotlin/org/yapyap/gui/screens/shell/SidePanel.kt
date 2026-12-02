package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.StubField
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.pinned_empty_body
import yapyap.composeapp.generated.resources.pinned_empty_headline
import yapyap.composeapp.generated.resources.pinned_panel_title
import yapyap.composeapp.generated.resources.pinned_search_placeholder

/** What the chat's right-hand panel shows; the header buttons open one and the active one is highlighted. */
enum class SidePanelKind { Members, Search, Pinned, Threads }

/** Width of the search, pinned and threads panels (the members panel keeps its own 264 dp). */
val SIDE_PANEL_WIDTH = 340.dp

/** The shared frame of the wide right-hand panels: a 49 dp title bar with a close button, then [content]. */
@Composable
fun SidePanelFrame(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    soon: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = yapColors
    Column(modifier.background(colors.bgApp).fillMaxHeight().width(SIDE_PANEL_WIDTH)) {
        Row(
            Modifier.fillMaxWidth().height(49.dp).padding(start = 16.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                title,
                style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (soon) {
                Spacer(Modifier.width(8.dp))
                SoonChip()
            }
            Spacer(Modifier.weight(1f))
            YapIconButton(FontAwesomeIcons.Solid.Times, stringResource(Res.string.desc_close_panel), onClose)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        content()
    }
}

/** W26: the pinned-messages panel; real chrome with an empty list until pinning exists. */
@Composable
fun PinnedPanel(onClose: () -> Unit, modifier: Modifier = Modifier) {
    SidePanelFrame(
        stringResource(Res.string.pinned_panel_title),
        onClose,
        modifier,
        soon = !LocalCapabilities.current.pins,
    ) {
        StubField(
            stringResource(Res.string.pinned_search_placeholder),
            Modifier.padding(12.dp),
        )
        EmptyState(
            FontAwesomeIcons.Solid.Thumbtack,
            stringResource(Res.string.pinned_empty_headline),
            stringResource(Res.string.pinned_empty_body),
        )
    }
}
