package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors

/**
 * The card inside a [ScrimOverlay]. It swallows clicks, so a press on a non-clickable part of the
 * card does not reach the scrim and dismiss it. A [contentPadding] of zero lets the content reach the card's edges.
 */
@Composable
fun YapDialogCard(modifier: Modifier = Modifier, contentPadding: Dp = 20.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.md))
            .background(yapColors.bgSurface)
            .swallowTaps()
            .padding(contentPadding),
        content = content,
    )
}
