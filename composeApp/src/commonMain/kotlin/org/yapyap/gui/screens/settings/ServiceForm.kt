package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

// The parts the services pane's forms share.

@Composable
fun FormField(
    label: String,
    value: String,
    busy: Boolean,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onChange: (String) -> Unit,
) {
    FormFieldLabel(label)
    YapTextField(value, onChange, enabled = !busy, visualTransformation = visualTransformation)
}

@Composable
fun FormFieldLabel(text: String) {
    BasicText(
        text,
        style = yapType.bodyXsMedium.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp),
    )
}

@Composable
fun FormNote(text: String) {
    BasicText(
        text,
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
}
