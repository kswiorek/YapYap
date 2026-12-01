package org.yapyap.gui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** A centred icon, headline and explanation: the empty state of a list, panel or stub tab. */
@Composable
fun EmptyState(
    icon: ImageVector,
    headline: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Column(
        modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(40.dp), colors.iconMuted)
        BasicText(
            headline,
            style = yapType.headingSm.copy(color = colors.textDefault, textAlign = TextAlign.Center),
            modifier = Modifier.padding(top = 16.dp),
        )
        BasicText(
            body,
            style = yapType.bodySm.copy(color = colors.textMuted, textAlign = TextAlign.Center),
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
