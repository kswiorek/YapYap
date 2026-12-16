package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** Stub page: real chrome + placeholder content + Soon chip (docs/gui/03-ux-patterns.md §8.2). */
@Composable
fun StubPage(
    title: String,
    headline: String,
    explanation: String,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Box(
        modifier.fillMaxSize().background(colors.bgChat).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.fillMaxWidth().widthIn(max = PAGE_CONTENT_WIDTH),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    title,
                    style = yapType.headingXl.copy(
                        color = colors.textStrong,
                        textAlign = TextAlign.Center,
                    ),
                )
                Spacer(Modifier.width(8.dp))
                SoonChip()
            }
            Spacer(Modifier.height(16.dp))
            BasicText(
                headline,
                style = yapType.headingSm.copy(
                    color = colors.textDefault,
                    textAlign = TextAlign.Center,
                ),
            )
            Spacer(Modifier.height(8.dp))
            BasicText(
                explanation,
                style = yapType.bodySm.copy(
                    color = colors.textMuted,
                    textAlign = TextAlign.Center,
                ),
            )
        }
    }
}
