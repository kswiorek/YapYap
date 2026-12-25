package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.prefs.MessageDisplay
import org.yapyap.gui.session.YapSession
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_msg_display
import yapyap.composeapp.generated.resources.settings_msg_display_compact
import yapyap.composeapp.generated.resources.settings_msg_display_cozy
import yapyap.composeapp.generated.resources.settings_msg_display_desc
import yapyap.composeapp.generated.resources.settings_nav_appearance
import yapyap.composeapp.generated.resources.settings_zoom
import yapyap.composeapp.generated.resources.settings_zoom_desc

private val ZOOM_PRESETS = listOf(75, 100, 125, 150, 175, 200)

@Composable
fun AppearancePane(session: YapSession) {
    val prefs by session.prefsController.prefs.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_appearance))
    ThemeSettings(prefs.appearance) { change ->
        session.prefsController.update { it.copy(appearance = change(it.appearance)) }
    }
    SettingsRow(
        stringResource(Res.string.settings_msg_display),
        stringResource(Res.string.settings_msg_display_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_msg_display_cozy) to MessageDisplay.COZY,
                stringResource(Res.string.settings_msg_display_compact) to MessageDisplay.COMPACT,
            ),
            selected = prefs.appearance.messageDisplay,
            onSelect = { display ->
                session.prefsController.update { it.copy(appearance = it.appearance.copy(messageDisplay = display)) }
            },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_zoom),
        stringResource(Res.string.settings_zoom_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = ZOOM_PRESETS.map { "$it%" to it },
            selected = prefs.appearance.uiZoom,
            onSelect = { zoom -> session.prefsController.update { it.copy(appearance = it.appearance.copy(uiZoom = zoom)) } },
        )
    }
}
