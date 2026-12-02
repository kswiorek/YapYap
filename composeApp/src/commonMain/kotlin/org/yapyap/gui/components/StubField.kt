package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** A text field that cannot be edited yet: the real field's frame, dimmed, showing [text] or the [placeholder]. */
@Composable
fun StubField(
    placeholder: String,
    modifier: Modifier = Modifier,
    text: String = "",
) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.sm)
    Box(
        modifier.fillMaxWidth().alpha(0.6f)
            .clip(shape)
            .background(colors.bgApp.copy(alpha = 0.6f))
            .border(1.dp, colors.borderNormal, shape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicText(
            text.ifEmpty { placeholder },
            style = yapType.bodyMd.copy(color = if (text.isEmpty()) colors.textPlaceholder else colors.textDefault),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
