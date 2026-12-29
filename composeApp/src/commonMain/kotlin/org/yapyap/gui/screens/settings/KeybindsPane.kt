package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.OutsideSearch
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SearchableRow
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_keybind_close
import yapyap.composeapp.generated.resources.settings_keybind_mark_read
import yapyap.composeapp.generated.resources.settings_keybind_new_room
import yapyap.composeapp.generated.resources.settings_keybind_prev_next
import yapyap.composeapp.generated.resources.settings_keybind_settings
import yapyap.composeapp.generated.resources.settings_keybind_switcher
import yapyap.composeapp.generated.resources.settings_keybinds_note
import yapyap.composeapp.generated.resources.settings_keys_close
import yapyap.composeapp.generated.resources.settings_keys_mark_read
import yapyap.composeapp.generated.resources.settings_keys_new_room
import yapyap.composeapp.generated.resources.settings_keys_prev_next
import yapyap.composeapp.generated.resources.settings_keys_settings
import yapyap.composeapp.generated.resources.settings_keys_switcher
import yapyap.composeapp.generated.resources.settings_nav_keybinds

/** The shortcuts, as (keys, action) label resources. */
private val KEYBINDS = listOf(
    Res.string.settings_keys_switcher to Res.string.settings_keybind_switcher,
    Res.string.settings_keys_new_room to Res.string.settings_keybind_new_room,
    Res.string.settings_keys_close to Res.string.settings_keybind_close,
    Res.string.settings_keys_prev_next to Res.string.settings_keybind_prev_next,
    Res.string.settings_keys_settings to Res.string.settings_keybind_settings,
    Res.string.settings_keys_mark_read to Res.string.settings_keybind_mark_read,
)

@Composable
fun KeybindsPane() {
    PaneTitle(stringResource(Res.string.settings_nav_keybinds))
    KEYBINDS.forEach { (keys, action) ->
        SearchableRow(stringResource(action), description = stringResource(keys)) { texts ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                BasicText(
                    stringResource(keys),
                    style = yapType.bodySmMedium.copy(color = yapColors.textDefault),
                    modifier = Modifier.weight(1f).then(texts),
                )
                BasicText(
                    stringResource(action),
                    style = yapType.bodySm.copy(color = yapColors.textSubtle),
                    modifier = texts,
                )
            }
        }
    }
    OutsideSearch {
        BasicText(
            stringResource(Res.string.settings_keybinds_note),
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}
