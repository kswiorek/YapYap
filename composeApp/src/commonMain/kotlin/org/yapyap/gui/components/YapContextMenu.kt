package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/**
 * One row of a [YapContextMenu]. A [danger] row is red; a [trailing] chip (such as `Soon`) sits at its end; a row that
 * is not [enabled] is dimmed and does nothing.
 */
class ContextMenuItem(
    val icon: ImageVector,
    val label: String,
    val danger: Boolean = false,
    val enabled: Boolean = true,
    val trailing: (@Composable () -> Unit)? = null,
    val onClick: () -> Unit,
)

/**
 * A right-click menu at [offset] from its parent's top-left: icon rows that highlight on hover,
 * close on a pick, an outside click or Esc. A null entry in [items] draws a divider. A [header], when given, sits
 * above the items and is followed by a divider; it must fit the menu's width.
 */
@Composable
fun YapContextMenu(
    offset: IntOffset,
    items: List<ContextMenuItem?>,
    onDismiss: () -> Unit,
    header: (@Composable () -> Unit)? = null,
) {
    val window = LocalWindowPixels.current
    val position = remember(offset, window) { CursorMenuPosition(offset, window) }
    Popup(position, onDismissRequest = onDismiss, properties = popupProperties(focusable = true)) {
        // A popup is its own layout hierarchy but inherits the selection registrar of a SelectionContainer
        // around its caller (a message group): its labels must not join that selection, or pressing one
        // starts a selection across two hierarchies and Compose throws.
        DisableSelection { MenuItems(items, onDismiss, header) }
    }
}

/**
 * Opens a menu at [offset] from its anchor's top-left, the cursor, the way a desktop does: to its right and below it,
 * or to its left and above it where the window has no room, rather than shifted away from the cursor.
 */
private class CursorMenuPosition(private val offset: IntOffset, private val window: IntSize) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val at = anchorBounds.topLeft + offset
        val bounds = popupWindowSize(windowSize, window)
        val x = if (at.x + popupContentSize.width <= bounds.width) at.x else at.x - popupContentSize.width
        val y = if (at.y + popupContentSize.height <= bounds.height) at.y else at.y - popupContentSize.height
        return IntOffset(
            x.coerceIn(0, maxOf(0, bounds.width - popupContentSize.width)),
            y.coerceIn(0, maxOf(0, bounds.height - popupContentSize.height)),
        )
    }
}

@Composable
private fun MenuItems(items: List<ContextMenuItem?>, onDismiss: () -> Unit, header: (@Composable () -> Unit)?) {
    FloatingSurface(Modifier.width(IntrinsicSize.Max).widthIn(min = 188.dp, max = 280.dp)) {
        Column(Modifier.padding(6.dp)) {
            header?.let {
                it()
                MenuDivider()
            }
            items.forEach { item ->
                if (item == null) {
                    MenuDivider()
                } else {
                    MenuRow(item) {
                        onDismiss()
                        item.onClick()
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuDivider() {
    Spacer(
        Modifier.padding(horizontal = 4.dp, vertical = 4.dp).fillMaxWidth().height(1.dp)
            .background(yapColors.borderNormal),
    )
}

@Composable
private fun MenuRow(item: ContextMenuItem, onPick: () -> Unit) {
    val colors = yapColors
    val hover = remember { MutableInteractionSource() }
    val pointerOver by hover.collectIsHoveredAsState()
    val hovered = pointerOver && item.enabled
    val tint = when {
        !item.enabled -> colors.textMuted
        item.danger && hovered -> Color.White
        item.danger -> colors.danger
        hovered -> colors.textStrong
        else -> colors.textDefault
    }
    val background = when {
        !hovered -> Color.Transparent
        item.danger -> colors.danger
        else -> colors.brand
    }
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(background)
            .hoverable(hover)
            .clickable(interactionSource = hover, indication = null, enabled = item.enabled, role = Role.Button, onClick = onPick)
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            item.label,
            style = yapType.bodySmMedium.copy(color = if (hovered && !item.danger) Color.White else tint),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        item.trailing?.let {
            Spacer(Modifier.width(8.dp))
            it()
        }
        Spacer(Modifier.width(12.dp))
        Icon(item.icon, null, Modifier.size(14.dp), if (hovered && !item.danger) Color.White else tint)
    }
}
