package org.yapyap.gui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import org.yapyap.gui.platform.touchInput
import kotlin.math.roundToInt

/**
 * Wraps [content] with one action menu: a popup at the pointer's right-click on a pointer, or a sheet opened by a
 * long press on touch. [items] and [header] follow recomposition while a sheet is open; [header] receives a dismiss
 * callback so a choice inside it can close the sheet.
 */
@Composable
fun YapActionMenuArea(
    items: List<ContextMenuItem?>,
    modifier: Modifier = Modifier,
    header: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
    enabled: Boolean = true,
    contentAlignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.(open: () -> Unit) -> Unit,
) {
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    val openSheet = LocalOpenSheet.current
    val currentItems by rememberUpdatedState(items)
    val currentHeader by rememberUpdatedState(header)
    val touch = touchInput()
    fun openMenu() {
        if (!enabled) return
        if (touch) {
            openSheet { dismiss -> YapActionList(currentItems, dismiss) { currentHeader?.invoke(dismiss) } }
        } else {
            menuAt = IntOffset.Zero
        }
    }
    val trigger = when {
        !enabled -> Modifier
        touch -> Modifier.onTouchLongPress(Unit) { openMenu() }
        else -> Modifier.onSecondaryPress {
            menuAt = IntOffset(it.x.roundToInt(), it.y.roundToInt())
            true
        }
    }
    Box(modifier.then(trigger), contentAlignment = contentAlignment) {
        content(::openMenu)
        if (!touch) {
            menuAt?.let { at ->
                val popupHeader: (@Composable () -> Unit)? = header?.let { h -> { h { menuAt = null } } }
                YapContextMenu(offset = at, items = items, header = popupHeader, onDismiss = { menuAt = null })
            }
        }
    }
}
