package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.session.YapSession
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_badges
import yapyap.composeapp.generated.resources.settings_badges_desc
import yapyap.composeapp.generated.resources.settings_desktop_notif
import yapyap.composeapp.generated.resources.settings_desktop_notif_desc
import yapyap.composeapp.generated.resources.settings_nav_notifications
import yapyap.composeapp.generated.resources.settings_notify_focused
import yapyap.composeapp.generated.resources.settings_notify_focused_desc
import yapyap.composeapp.generated.resources.settings_push
import yapyap.composeapp.generated.resources.settings_push_desc
import yapyap.composeapp.generated.resources.settings_sound
import yapyap.composeapp.generated.resources.settings_sound_desc

@Composable
fun NotificationsPane(session: YapSession) {
    val prefs by session.prefsController.prefs.collectAsState()
    val notifications = prefs.notifications
    PaneTitle(stringResource(Res.string.settings_nav_notifications))
    SettingsRow(
        stringResource(Res.string.settings_desktop_notif),
        stringResource(Res.string.settings_desktop_notif_desc),
    ) {
        YapSwitch(notifications.desktopNotifications, { v ->
            session.prefsController.update { it.copy(notifications = it.notifications.copy(desktopNotifications = v)) }
        })
    }
    SettingsRow(
        stringResource(Res.string.settings_notify_focused),
        stringResource(Res.string.settings_notify_focused_desc),
    ) {
        YapSwitch(notifications.notifyWhenFocused, { v ->
            session.prefsController.update { it.copy(notifications = it.notifications.copy(notifyWhenFocused = v)) }
        })
    }
    SettingsRow(
        stringResource(Res.string.settings_sound),
        stringResource(Res.string.settings_sound_desc)
    ) {
        YapSwitch(notifications.sound, { v ->
            session.prefsController.update { it.copy(notifications = it.notifications.copy(sound = v)) }
        })
    }
    SettingsRow(
        stringResource(Res.string.settings_badges),
        stringResource(Res.string.settings_badges_desc)
    ) { SoonChip() }
    SettingsRow(stringResource(Res.string.settings_push), stringResource(Res.string.settings_push_desc)) { SoonChip() }
}
