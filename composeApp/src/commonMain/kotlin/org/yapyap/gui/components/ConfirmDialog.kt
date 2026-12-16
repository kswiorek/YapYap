package org.yapyap.gui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.ExclamationTriangle
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.typed_confirm_hint

@Composable
fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    dangerous: Boolean = true,
    requireTypedText: String? = null,
    typedText: String = "",
    onTypedTextChange: (String) -> Unit = {},
) {
    val colors = yapColors
    // Scrim click and Esc cancel.
    // Enter confirms (universal ScrimOverlay onConfirm), gated on the typed text.
    val canConfirm = requireTypedText == null || typedText == requireTypedText
    ScrimOverlay(
        onDismiss = onCancel,
        maxContentWidth = WIDE_DIALOG_WIDTH,
        onConfirm = onConfirm,
        confirmEnabled = canConfirm,
    ) {
        YapDialogCard {
            BasicText(title, style = yapType.headingLg.copy(color = colors.textStrong))
            BasicText(
                body,
                style = yapType.bodySm.copy(color = colors.textSubtle),
                modifier = Modifier.padding(top = 8.dp),
            )
            if (requireTypedText != null) {
                YapTextField(
                    value = typedText,
                    onValueChange = onTypedTextChange,
                    placeholder = stringResource(Res.string.typed_confirm_hint, requireTypedText),
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onClick = onCancel,
                    variant = YapButtonVariant.Secondary,
                    modifier = Modifier.padding(end = 8.dp),
                    icon = FontAwesomeIcons.Solid.Times,
                )
                YapButton(
                    confirmLabel,
                    onClick = onConfirm,
                    variant = if (dangerous) YapButtonVariant.Danger else YapButtonVariant.Primary,
                    enabled = requireTypedText == null || typedText == requireTypedText,
                    icon = if (dangerous) FontAwesomeIcons.Solid.ExclamationTriangle else FontAwesomeIcons.Solid.Check,
                )
            }
        }
    }
}
