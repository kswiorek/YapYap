package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/**
 * A dialog that is a [YapDialogCard] at most [maxWidth] wide over a [ScrimOverlay], and a full screen on a Compact
 * window (docs/gui/02-layout-and-adaptive.md §2), where a card would be a cramped strip. [onDismiss], [onConfirm] and
 * [confirmEnabled] are the scrim's; [modifier] applies to the card and to the screen alike.
 */
@Composable
fun YapModal(
    onDismiss: (() -> Unit)?,
    maxWidth: Dp,
    modifier: Modifier = Modifier,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (LocalWidthClass.current == WidthClass.Compact) {
        ScrimOverlay(onDismiss, onConfirm = onConfirm, confirmEnabled = confirmEnabled) {
            // Swallows clicks like the card: the scrim beneath would take them as a dismissal.
            Column(
                modifier.fillMaxSize()
                    .background(yapColors.bgSurface)
                    .clickable(interactionSource = null, indication = null) { }
                    .padding(20.dp),
                content = content,
            )
        }
    } else {
        ScrimOverlay(onDismiss, maxContentWidth = maxWidth, onConfirm = onConfirm, confirmEnabled = confirmEnabled) {
            YapDialogCard(modifier, content)
        }
    }
}
