package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.components_soon

@Composable
fun SoonChip(modifier: Modifier = Modifier) {
    val colors = yapColors
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(YapRadius.xs))
            .background(colors.modSubtle)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        BasicText(
            stringResource(Res.string.components_soon),
            style = yapType.bodyXsMedium.copy(
                color = colors.textMuted,
                letterSpacing = 0.4.sp,
            ),
        )
    }
}
