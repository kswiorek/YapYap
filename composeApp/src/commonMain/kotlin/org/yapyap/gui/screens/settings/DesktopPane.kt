package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.platform.Autostart
import org.yapyap.gui.platform.DesktopIntegration
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_autostart
import yapyap.composeapp.generated.resources.settings_autostart_desc
import yapyap.composeapp.generated.resources.settings_autostart_desc_window
import yapyap.composeapp.generated.resources.settings_autostart_failed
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
    desktop.autostart?.let { AutostartRow(session, it, trayAvailable) }
}

/** Shows what the system says, now and after each change, so a refused change flips the switch back. */
@Composable
private fun AutostartRow(session: YapSession, autostart: Autostart, trayAvailable: Boolean) {
    // Null until the system answered.
    var on by remember(autostart) { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(Res.string.settings_autostart_failed)
    suspend fun read() {
        on = runGuarded { autostart.isOn() }.getOrDefault(false)
    }
    LaunchedEffect(autostart) { read() }
    SettingsRow(
        stringResource(Res.string.settings_autostart),
        stringResource(
            if (trayAvailable) Res.string.settings_autostart_desc else Res.string.settings_autostart_desc_window,
        ),
    ) {
        YapSwitch(
            checked = on == true,
            onCheckedChange = { wanted ->
                scope.launch {
                    runGuarded { autostart.set(wanted) }.onFailure { session.showToast(failed, ToastKind.Error) }
                    read()
                }
            },
            label = stringResource(Res.string.settings_autostart),
            enabled = on != null,
        )
    }
}
