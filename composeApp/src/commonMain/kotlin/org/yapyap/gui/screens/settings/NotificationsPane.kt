package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.backgroundModeChoice
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_background
import yapyap.composeapp.generated.resources.settings_background_always_on
import yapyap.composeapp.generated.resources.settings_background_desc
import yapyap.composeapp.generated.resources.settings_background_periodic
import yapyap.composeapp.generated.resources.settings_background_push
import yapyap.composeapp.generated.resources.settings_badges
import yapyap.composeapp.generated.resources.settings_badges_desc
import yapyap.composeapp.generated.resources.settings_desktop_notif
import yapyap.composeapp.generated.resources.settings_desktop_notif_desc
import yapyap.composeapp.generated.resources.settings_nav_notifications
import yapyap.composeapp.generated.resources.settings_notify_focused
import yapyap.composeapp.generated.resources.settings_notify_focused_desc
import yapyap.composeapp.generated.resources.settings_sound
import yapyap.composeapp.generated.resources.settings_sound_desc

@Composable
fun NotificationsPane(session: YapSession, runtime: OrchestratorRuntime) {
    val prefs by session.prefsController.prefs.collectAsState()
    val notifications = prefs.notifications
    PaneTitle(stringResource(Res.string.settings_nav_notifications))
    SettingsRow(
        stringResource(Res.string.settings_desktop_notif),
        stringResource(Res.string.settings_desktop_notif_desc),
    ) {
        YapSwitch(
            checked = notifications.desktopNotifications,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(notifications = it.notifications.copy(desktopNotifications = v)) }
            },
            label = stringResource(Res.string.settings_desktop_notif),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_notify_focused),
        stringResource(Res.string.settings_notify_focused_desc),
    ) {
        YapSwitch(
            checked = notifications.notifyWhenFocused,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(notifications = it.notifications.copy(notifyWhenFocused = v)) }
            },
            label = stringResource(Res.string.settings_notify_focused),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_sound),
        stringResource(Res.string.settings_sound_desc)
    ) {
        YapSwitch(
            checked = notifications.sound,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(notifications = it.notifications.copy(sound = v)) }
            },
            label = stringResource(Res.string.settings_sound),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_badges),
        stringResource(Res.string.settings_badges_desc)
    ) { SoonChip() }
    if (backgroundModeChoice()) {
        SettingsRow(
            stringResource(Res.string.settings_background),
            stringResource(Res.string.settings_background_desc),
            stackOnCompact = true,
        ) {
            YapChipChoice(
                options = listOf(
                    stringResource(Res.string.settings_background_push) to BackgroundMode.PUSH,
                    stringResource(Res.string.settings_background_periodic) to BackgroundMode.PERIODIC,
                    stringResource(Res.string.settings_background_always_on) to BackgroundMode.ALWAYS_ON,
                ),
                selected = notifications.background,
                onSelect = { mode ->
                    session.prefsController.update { it.copy(notifications = it.notifications.copy(background = mode)) }
                },
            )
        }
    }
    if (LocalCapabilities.current.pushNotifications && notifications.background == BackgroundMode.PUSH) {
        PushWakeRows(session, runtime)
    }
}
