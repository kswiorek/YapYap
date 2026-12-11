package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Thumbtack
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.PanelResizeHandle
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.mentions.LocalReferenceNames
import org.yapyap.gui.state.PinnedController
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close_panel
import yapyap.composeapp.generated.resources.pinned_empty_body
import yapyap.composeapp.generated.resources.pinned_empty_headline
import yapyap.composeapp.generated.resources.pinned_panel_title
import yapyap.composeapp.generated.resources.room_unknown_user

/** What the chat's right-hand panel shows; the header buttons open one and the active one is highlighted. */
enum class SidePanelKind { Members, Search, Pinned, Threads }

/** The narrowest a side panel can be dragged. */
private val SIDE_PANEL_MIN_WIDTH = 280.dp

/**
 * The shared frame of the wide right-hand panels: a 49 dp title bar with a close button, then [content].
 * It fills the width its dock gives it.
 */
@Composable
fun SidePanelFrame(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    soon: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = yapColors
    Column(modifier.background(colors.bgApp).fillMaxSize()) {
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

/** W26: the room's pinned messages, oldest pin first as the core lists them; a click shows the message in its place. */
@Composable
fun PinnedPanel(
    controller: PinnedController,
    names: Map<AccountId, String>,
    use24h: Boolean,
    onOpen: (MessageDisplayItem.Text) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(controller) { controller.refresh() }
    val items by controller.items.collectAsState()
    val pinned = remember(items) { items.filterIsInstance<MessageDisplayItem.Text>() }
    SidePanelFrame(stringResource(Res.string.pinned_panel_title), onClose, modifier) {
        if (pinned.isEmpty()) {
            EmptyState(
                FontAwesomeIcons.Solid.Thumbtack,
                stringResource(Res.string.pinned_empty_headline),
                stringResource(Res.string.pinned_empty_body),
            )
        } else {
            LazyColumn(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                items(pinned, key = { it.messageId.value.toString() }) { item ->
                    PinnedRow(item, names, use24h, onClick = { onOpen(item) })
                }
            }
        }
    }
}

@Composable
private fun PinnedRow(
    item: MessageDisplayItem.Text,
    names: Map<AccountId, String>,
    use24h: Boolean,
    onClick: () -> Unit
) {
    val colors = yapColors
    val name = names[item.accountId] ?: stringResource(Res.string.room_unknown_user)
    val references = LocalReferenceNames.current
    val excerpt = remember(item.text, references) { quoteExcerpt(item.text, references) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
    ) {
        YapAvatar(item.accountId, name, size = 36.dp)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    name,
                    style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                BasicText(
                    "  " + groupStampText(item.timestamp, use24h),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                )
            }
            if (excerpt.isNotEmpty()) {
                BasicText(
                    excerpt,
                    style = yapType.bodySm.copy(color = colors.textSubtle),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

/**
 * Docks a right-hand panel beside the chat, set apart by a gutter. With a [width] the panel is that wide,
 * kept between its minimum and [maxWidth], and dragging the gutter resizes it: the width follows the
 * pointer while dragged and [onResized] gets the final one on release. Without one (the members panel)
 * the panel keeps its own width and the gutter only separates.
 */
@Composable
fun SidePanelDock(
    width: Dp?,
    maxWidth: Dp,
    onResized: (Dp) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var dragging by remember { mutableStateOf<Dp?>(null) }
    Row(modifier.fillMaxHeight()) {
        if (width == null) {
            Box(Modifier.width(1.dp).fillMaxHeight().background(yapColors.borderNormal))
            content()
            return@Row
        }
        val upper = maxOf(SIDE_PANEL_MIN_WIDTH, maxWidth)
        val shown = (dragging ?: width).coerceIn(SIDE_PANEL_MIN_WIDTH, upper)
        PanelResizeHandle(
            // The gutter is on the panel's left edge: a drag to the left widens it.
            onDrag = { delta -> dragging = ((dragging ?: shown) - delta).coerceIn(SIDE_PANEL_MIN_WIDTH, upper) },
            onDragStopped = {
                dragging?.let(onResized)
                dragging = null
            },
        )
        Box(Modifier.width(shown).fillMaxHeight()) { content() }
    }
}
