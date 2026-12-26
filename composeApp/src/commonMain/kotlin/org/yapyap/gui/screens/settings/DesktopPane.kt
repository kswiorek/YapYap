package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.platform.DesktopIntegration
import org.yapyap.gui.session.YapSession
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_keep_in_tray
import yapyap.composeapp.generated.resources.settings_keep_in_tray_desc
import yapyap.composeapp.generated.resources.settings_keep_in_tray_unavailable
import yapyap.composeapp.generated.resources.settings_nav_desktop

/** How the app runs on this computer outside its window. */
@Composable
fun DesktopPane(session: YapSession, desktop: DesktopIntegration) {
    val prefs by session.prefsController.prefs.collectAsState()
    val trayAvailable by desktop.trayAvailable.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_desktop))
    SettingsRow(
        stringResource(Res.string.settings_keep_in_tray),
        stringResource(
            if (trayAvailable) Res.string.settings_keep_in_tray_desc else Res.string.settings_keep_in_tray_unavailable,
        ),
    ) {
        YapSwitch(
            checked = prefs.desktop.keepInTray && trayAvailable,
            onCheckedChange = { on -> session.prefsController.update { it.copy(desktop = it.desktop.copy(keepInTray = on)) } },
            label = stringResource(Res.string.settings_keep_in_tray),
            enabled = trayAvailable,
        )
    }
}
