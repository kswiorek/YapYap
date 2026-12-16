package org.yapyap.gui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.desc_close

/**
 * The shared shape of the form dialogs: a [ScrimOverlay] holding a [YapDialogCard] with a [title] and close button on
 * top, the [content] in the middle and a cancel / confirm footer. Enter fires [onConfirm] while [confirmEnabled].
 */
@Composable
fun YapFormDialog(
    title: String,
    maxContentWidth: Dp,
    confirmLabel: String,
    confirmIcon: ImageVector,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = yapColors
    ScrimOverlay(
        onDismiss = onDismiss,
        maxContentWidth = maxContentWidth,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
    ) {
        YapDialogCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    title,
                    style = yapType.headingXl.copy(color = colors.textStrong),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onDismiss,
                    size = 16.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                )
            }
            Spacer(Modifier.height(12.dp))
            content()
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onClick = onDismiss,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Times,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(confirmLabel, onClick = onConfirm, enabled = confirmEnabled, icon = confirmIcon)
            }
        }
    }
}
