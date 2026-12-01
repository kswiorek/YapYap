package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors

/** The raised surface of popups and menus: rounded, bordered, with a soft shadow. */
@Composable
fun FloatingSurface(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.md)
    Box(
        modifier.shadow(12.dp, shape)
            .clip(shape)
            .background(colors.bgSurfaceHighest)
            .border(1.dp, colors.borderNormal, shape),
    ) { content() }
}
