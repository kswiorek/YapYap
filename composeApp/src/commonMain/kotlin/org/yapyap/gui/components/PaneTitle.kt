package org.yapyap.gui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

/** The heading above the content of a Settings pane; a search leaves it out, as [OutsideSearch] says. */
@Composable
fun PaneTitle(text: String, modifier: Modifier = Modifier) = OutsideSearch {
    BasicText(
        text,
        style = yapType.headingXs.copy(color = yapColors.textStrong),
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** The uppercase heading of a group of rows in a Settings pane; a search leaves it out. */
@Composable
fun PaneGroupTitle(text: String) = OutsideSearch {
    BasicText(
        text.uppercase(),
        style = yapType.headingXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}
