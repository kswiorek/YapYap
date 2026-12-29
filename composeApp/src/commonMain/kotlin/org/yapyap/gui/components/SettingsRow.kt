package org.yapyap.gui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_search_on_its_page

/**
 * A settings row: [title] and [description] on the left, [control] on the right. On a Compact window
 * [stackOnCompact] puts the control beneath the text across the full width, for wide controls (a chip
 * group or a long button) that would otherwise squeeze the label into a one-letter column. A search finds the row
 * ([SearchableRow]); one that [needsItsPage], because it opens the microphone or the camera, says so there in place of
 * its control.
 */
@Composable
fun SettingsRow(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    stackOnCompact: Boolean = false,
    needsItsPage: Boolean = false,
    control: @Composable () -> Unit,
) {
    if (stackOnCompact && LocalWidthClass.current == WidthClass.Compact) {
        StackedSettingsRow(title, description, modifier, control)
        return
    }
    val onlyOnItsPage = needsItsPage && LocalRowSearch.current != null
    SearchableRow(title, modifier, description) { texts ->
        // Flex row (`label flex:1 + control auto`), like Discord's 48 dp rows.
        // fillMaxWidth is load-bearing: without it the Row wraps content and the
        // control overlaps the label — one source of the "text overlaps itself" bug.
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).then(texts)) {
                SettingsRowLabel(title, description)
                if (onlyOnItsPage) {
                    BasicText(
                        stringResource(Res.string.settings_search_on_its_page),
                        style = yapType.bodyXs.copy(color = yapColors.textLink),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            if (!onlyOnItsPage) {
                Spacer(Modifier.width(12.dp))
                control()
            }
        }
    }
}

/** A settings row with [control] beneath the text on any window, for one too wide to share a line with it. */
@Composable
fun StackedSettingsRow(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    control: @Composable () -> Unit,
) {
    SearchableRow(title, modifier, description) { texts ->
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
            Column(texts) { SettingsRowLabel(title, description) }
            Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { control() }
        }
    }
}

@Composable
private fun SettingsRowLabel(title: String, description: String) {
    BasicText(
        title,
        style = yapType.bodySmMedium.copy(color = yapColors.textDefault),
    )
    if (description.isNotBlank()) {
        BasicText(
            description,
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
