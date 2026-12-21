package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.prefs.ThemeMode
import org.yapyap.gui.session.YapSession
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_accent
import yapyap.composeapp.generated.resources.settings_accent_desc
import yapyap.composeapp.generated.resources.settings_msg_display
import yapyap.composeapp.generated.resources.settings_msg_display_desc
import yapyap.composeapp.generated.resources.settings_nav_appearance
import yapyap.composeapp.generated.resources.settings_sidebar
import yapyap.composeapp.generated.resources.settings_sidebar_range
import yapyap.composeapp.generated.resources.settings_theme
import yapyap.composeapp.generated.resources.settings_theme_dark
import yapyap.composeapp.generated.resources.settings_theme_desc
import yapyap.composeapp.generated.resources.settings_theme_light
import yapyap.composeapp.generated.resources.settings_theme_system
import yapyap.composeapp.generated.resources.settings_zoom
import yapyap.composeapp.generated.resources.settings_zoom_desc

private val ZOOM_PRESETS = listOf(75, 100, 125, 150, 175, 200)

@Composable
fun AppearancePane(session: YapSession) {
    val prefs by session.prefsController.prefs.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_appearance))
    SettingsRow(
        stringResource(Res.string.settings_theme),
        stringResource(Res.string.settings_theme_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_theme_dark) to ThemeMode.DARK,
                stringResource(Res.string.settings_theme_light) to ThemeMode.LIGHT,
                stringResource(Res.string.settings_theme_system) to ThemeMode.SYSTEM,
            ),
            selected = prefs.appearance.theme,
            onSelect = { theme -> session.prefsController.update { it.copy(appearance = it.appearance.copy(theme = theme)) } },
        )
    }
    SettingsRow(stringResource(Res.string.settings_msg_display), stringResource(Res.string.settings_msg_display_desc)) {
        SoonChip()
    }
    SettingsRow(stringResource(Res.string.settings_sidebar), stringResource(Res.string.settings_sidebar_range)) {
        SoonChip()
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
    SettingsRow(stringResource(Res.string.settings_accent), stringResource(Res.string.settings_accent_desc)) {
        SoonChip()
    }
}
