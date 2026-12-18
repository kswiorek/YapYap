package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

private val ROW_HEIGHT = 48.dp

/** What a sheet opened through [LocalOpenSheet] shows; it calls `dismiss` to close the sheet. */
typealias SheetContent = @Composable ColumnScope.(dismiss: () -> Unit) -> Unit

/**
 * Opens a [YapBottomSheet] over the whole window from anywhere inside the shell, which draws it: a sheet fills only
 * its parent, so a message row, the composer or the chat header cannot draw their own. A new sheet replaces the open
 * one; on touch, opening one also takes focus from the text field that has it, which hides the soft keyboard.
 */
val LocalOpenSheet = staticCompositionLocalOf<(SheetContent) -> Unit> { error("No sheet host provided") }

/**
 * The touch counterpart of a [YapContextMenu], drawn in a sheet: [items] in 48 dp rows (a null draws a divider),
 * under an optional [header]. A pick calls [dismiss] first, then the item. Scrolls when the sheet is too short.
 */
@Composable
fun YapActionList(items: List<ContextMenuItem?>, dismiss: () -> Unit, header: (@Composable () -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 8.dp)) {
        header?.let {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) { it() }
            ActionDivider()
        }
        items.forEach { item ->
            if (item == null) {
                ActionDivider()
            } else {
                ActionRow(item) {
                    dismiss()
                    item.onClick()
                }
            }
        }
    }
}

@Composable
private fun ActionDivider() {
    Spacer(
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().height(1.dp)
            .background(yapColors.borderNormal),
    )
}

@Composable
private fun ActionRow(item: ContextMenuItem, onPick: () -> Unit) {
    val colors = yapColors
    val tint = when {
        !item.enabled -> colors.textMuted
        item.danger -> colors.danger
        else -> colors.textDefault
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = ROW_HEIGHT)
            .padding(horizontal = 8.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .clickable(enabled = item.enabled, role = Role.Button, onClick = onPick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(item.icon, null, Modifier.size(18.dp), if (!item.enabled) colors.textMuted else if (item.danger) colors.danger else colors.iconDefault)
        Spacer(Modifier.width(16.dp))
        BasicText(
            item.label,
            style = yapType.bodyMdMedium.copy(color = tint),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        item.trailing?.let {
            Spacer(Modifier.width(8.dp))
            it()
        }
    }
}
