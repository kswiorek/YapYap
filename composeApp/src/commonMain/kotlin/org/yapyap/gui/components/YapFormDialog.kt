package org.yapyap.gui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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

/** The content width of a form dialog unless it needs more room. */
val FORM_DIALOG_WIDTH = 420.dp

/** The content width of a dialog holding a pick list or an invitation. */
val WIDE_DIALOG_WIDTH = 480.dp

/** The content width of a profile card. */
val PROFILE_DIALOG_WIDTH = 440.dp

/** The height cap of a profile card and of the profile editor. */
val PROFILE_DIALOG_MAX_HEIGHT = 640.dp

/**
 * A [YapModal] (a card, or the whole window on Compact) with a [title] and close button on top and the [content] below it. Enter
 * fires [onConfirm] while [confirmEnabled]. While not [dismissEnabled] the close button, scrim click and Esc do
 * nothing, for work that must finish first. A null [onDismiss] is a dialog closed only by its own buttons: no close
 * button, scrim click or Esc. A [maxHeight] caps the card (not the Compact screen), so a `weight(1f, fill = false)` child of [content] scrolls.
 */
@Composable
fun YapDialogFrame(
    title: String,
    onDismiss: (() -> Unit)?,
    maxContentWidth: Dp = FORM_DIALOG_WIDTH,
    maxHeight: Dp = Dp.Unspecified,
    onConfirm: (() -> Unit)? = null,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = yapColors
    // A full screen on Compact takes the window's height; the cap is the card's.
    val cap = if (LocalWidthClass.current == WidthClass.Compact) Modifier else Modifier.heightIn(max = maxHeight)
    YapModal(
        onDismiss = onDismiss.takeIf { dismissEnabled },
        maxWidth = maxContentWidth,
        modifier = cap,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                title,
                style = yapType.headingXl.copy(color = colors.textStrong),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onDismiss,
                    size = 16.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                    enabled = dismissEnabled,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        content()
    }
}

/** A [YapDialogFrame] with a cancel / confirm footer under the [content]. */
@Composable
fun YapFormDialog(
    title: String,
    confirmLabel: String,
    confirmIcon: ImageVector,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    maxContentWidth: Dp = FORM_DIALOG_WIDTH,
    maxHeight: Dp = Dp.Unspecified,
    confirmVariant: YapButtonVariant = YapButtonVariant.Primary,
    dismissEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    YapDialogFrame(
        title = title,
        onDismiss = onDismiss,
        maxContentWidth = maxContentWidth,
        maxHeight = maxHeight,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
        dismissEnabled = dismissEnabled,
    ) {
        content()
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            YapButton(
                stringResource(Res.string.common_cancel),
                onClick = onDismiss,
                variant = YapButtonVariant.Secondary,
                enabled = dismissEnabled,
                icon = FontAwesomeIcons.Solid.Times,
            )
            Spacer(Modifier.width(8.dp))
            YapButton(
                confirmLabel,
                onClick = onConfirm,
                enabled = confirmEnabled,
                variant = confirmVariant,
                icon = confirmIcon,
            )
        }
    }
}
