package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.ToastMessage
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

@Composable
fun ToastHost(message: ToastMessage?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (message == null) return
    val colors = yapColors
    val accent = when (message.kind) {
        ToastKind.Info -> colors.info
        ToastKind.Success -> colors.positive
        ToastKind.Error -> colors.danger
    }
    // Overlay slot: caller aligns BottomCenter inside the shell Box, so the toast
    // floats 24 dp above the bottom edge instead of taking layout space.
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        Row(
            Modifier
                .padding(bottom = 24.dp)
                .widthIn(max = 280.dp)
                .height(IntrinsicSize.Min)
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(colors.bgSurfaceHigh)
                .clickable { onDismiss() },
        ) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(accent))
            BasicText(
                message.text,
                style = yapType.bodySm.copy(color = colors.textDefault),
                modifier = Modifier.padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
            )
        }
    }
}
