package org.yapyap.gui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

@Composable
fun InlineError(text: String, modifier: Modifier = Modifier) {
    Box(modifier = modifier.padding(top = 4.dp)) {
        BasicText(
            text,
            style = yapType.bodyXs.copy(color = yapColors.danger),
        )
    }
}
