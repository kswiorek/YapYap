package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.yapyap.gui.platform.longPressTextMenu
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

@Composable
fun YapTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    isError: Boolean = false,
    /** Off while the value is being saved: the text stays visible but cannot be edited. */
    enabled: Boolean = true,
    /** An optional inline action at the right edge of the field (for example, scanning a QR code). */
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val border = when {
        focused -> colors.brand
        isError -> colors.danger
        else -> colors.borderNormal
    }
    val frame = modifier
        .then(if (enabled) Modifier.longPressTextMenu() else Modifier)
        .yapTouchTarget()
        .clip(RoundedCornerShape(YapRadius.sm))
        .background(colors.bgApp.copy(alpha = 0.6f))
        .border(1.dp, border, RoundedCornerShape(YapRadius.sm))
        .fillMaxWidth()
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        modifier = if (trailing == null) frame.padding(horizontal = 12.dp, vertical = 10.dp) else frame,
        textStyle = yapType.bodyMd.copy(color = colors.textDefault),
        cursorBrush = SolidColor(colors.textDefault),
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        interactionSource = interaction,
        decorationBox = { inner ->
            val textField: @Composable () -> Unit = {
                // Placeholder must overlay the input (like CSS position:absolute),
                // not sit above it: wrap both in one Box so they share the same frame.
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        BasicText(
                            placeholder,
                            style = yapType.bodyMd.copy(color = colors.textPlaceholder),
                            maxLines = if (singleLine) 1 else Int.MAX_VALUE,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            }
            if (trailing == null) {
                textField()
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.weight(1f).padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) { textField() }
                    trailing()
                }
            }
        },
    )
}
