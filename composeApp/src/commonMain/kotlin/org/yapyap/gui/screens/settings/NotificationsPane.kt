package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.SettingGroups
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.prefs.AwayPrefs
import org.yapyap.gui.prefs.BackgroundMode
import org.yapyap.gui.prefs.MessageTextShown
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.gui.prefs.RingHere
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.backgroundModeChoice
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_alert_for
import yapyap.composeapp.generated.resources.settings_alert_for_all
import yapyap.composeapp.generated.resources.settings_alert_for_desc
import yapyap.composeapp.generated.resources.settings_alert_for_direct
import yapyap.composeapp.generated.resources.settings_away_after
import yapyap.composeapp.generated.resources.settings_away_after_desc
import yapyap.composeapp.generated.resources.settings_background
import yapyap.composeapp.generated.resources.settings_background_always_on
import yapyap.composeapp.generated.resources.settings_background_desc
import yapyap.composeapp.generated.resources.settings_background_periodic
import yapyap.composeapp.generated.resources.settings_background_push
import yapyap.composeapp.generated.resources.settings_badges
import yapyap.composeapp.generated.resources.settings_badges_desc
import yapyap.composeapp.generated.resources.settings_desktop_notif
import yapyap.composeapp.generated.resources.settings_desktop_notif_desc
import yapyap.composeapp.generated.resources.settings_do_not_disturb
import yapyap.composeapp.generated.resources.settings_do_not_disturb_desc
import yapyap.composeapp.generated.resources.settings_lock_is_away
import yapyap.composeapp.generated.resources.settings_lock_is_away_desc
import yapyap.composeapp.generated.resources.settings_message_text
import yapyap.composeapp.generated.resources.settings_message_text_always
import yapyap.composeapp.generated.resources.settings_message_text_desc
import yapyap.composeapp.generated.resources.settings_message_text_never
import yapyap.composeapp.generated.resources.settings_message_text_unlocked
import yapyap.composeapp.generated.resources.settings_minutes
import yapyap.composeapp.generated.resources.settings_nav_notifications
import yapyap.composeapp.generated.resources.settings_notify_focused
import yapyap.composeapp.generated.resources.settings_notify_focused_desc
import yapyap.composeapp.generated.resources.settings_quiet_on_pc
import yapyap.composeapp.generated.resources.settings_quiet_on_pc_desc
import yapyap.composeapp.generated.resources.settings_ring_here
import yapyap.composeapp.generated.resources.settings_ring_here_always
import yapyap.composeapp.generated.resources.settings_ring_here_desc
import yapyap.composeapp.generated.resources.settings_ring_here_unless_elsewhere
import yapyap.composeapp.generated.resources.settings_sound
import yapyap.composeapp.generated.resources.settings_sound_desc

@Composable
fun NotificationsPane(session: YapSession, runtime: OrchestratorRuntime) {
    val prefs by session.prefsController.prefs.collectAsState()
    val notifications = prefs.notifications
    PaneTitle(stringResource(Res.string.settings_nav_notifications))
    BlockedNotificationsRow(session)
    SettingsRow(
        stringResource(Res.string.settings_do_not_disturb),
        stringResource(Res.string.settings_do_not_disturb_desc),
    ) {
        YapSwitch(
            checked = notifications.doNotDisturb,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(notifications = it.notifications.copy(doNotDisturb = v)) }
            },
            label = stringResource(Res.string.settings_do_not_disturb),
        )
    }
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
    ) {
        YapSwitch(
            checked = notifications.showMentionBadges,
            onCheckedChange = { v ->
                session.prefsController.update { it.copy(notifications = it.notifications.copy(showMentionBadges = v)) }
            },
            label = stringResource(Res.string.settings_badges),
        )
    }
    val update: ((NotificationPrefs) -> NotificationPrefs) -> Unit = { change ->
        session.prefsController.update { it.copy(notifications = change(it.notifications)) }
    }
    SettingsRow(
        stringResource(Res.string.settings_ring_here),
        stringResource(Res.string.settings_ring_here_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_ring_here_always) to RingHere.ALWAYS,
                stringResource(Res.string.settings_ring_here_unless_elsewhere) to RingHere.UNLESS_ACTIVE_ELSEWHERE,
            ),
            selected = notifications.ringHere,
            onSelect = { choice -> update { it.copy(ringHere = choice) } },
        )
    }
    if (session.onDesktop) DesktopRows(session, runtime, prefs.away) { change ->
        session.prefsController.update { it.copy(away = change(it.away)) }
    }
    if (LocalCapabilities.current.pushNotifications) PhoneRows(notifications, update)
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

/** When the user counts as away from this computer, which others see, and what this computer then does for their phones. */
@Composable
private fun DesktopRows(
    session: YapSession,
    runtime: OrchestratorRuntime,
    away: AwayPrefs,
    update: ((AwayPrefs) -> AwayPrefs) -> Unit,
) {
    val settings by runtime.config.settings.collectAsState(initial = emptyList())
    settings.filter { it.group == SettingGroups.MY_PHONE }.forEach { BackendRow(session, runtime, it) }
    SettingsRow(
        stringResource(Res.string.settings_away_after),
        stringResource(Res.string.settings_away_after_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = AWAY_AFTER_MINUTES.map { stringResource(Res.string.settings_minutes, it) to it },
            selected = away.awayAfterMinutes,
            onSelect = { minutes -> update { it.copy(awayAfterMinutes = minutes) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_lock_is_away),
        stringResource(Res.string.settings_lock_is_away_desc),
    ) {
        YapSwitch(
            checked = away.lockCountsAsAway,
            onCheckedChange = { v -> update { it.copy(lockCountsAsAway = v) } },
            label = stringResource(Res.string.settings_lock_is_away),
        )
    }
}

private val AWAY_AFTER_MINUTES = listOf(1, 2, 5, 10)

/** What this phone alerts for, and what its notifications show. */
@Composable
private fun PhoneRows(notifications: NotificationPrefs, update: ((NotificationPrefs) -> NotificationPrefs) -> Unit) {
    SettingsRow(
        stringResource(Res.string.settings_quiet_on_pc),
        stringResource(Res.string.settings_quiet_on_pc_desc),
    ) {
        YapSwitch(
            checked = notifications.quietWhileActiveOnPc,
            onCheckedChange = { v -> update { it.copy(quietWhileActiveOnPc = v) } },
            label = stringResource(Res.string.settings_quiet_on_pc),
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_alert_for),
        stringResource(Res.string.settings_alert_for_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_alert_for_all) to AlertFor.ALL,
                stringResource(Res.string.settings_alert_for_direct) to AlertFor.DIRECT_AND_MENTIONS,
            ),
            selected = notifications.alertFor,
            onSelect = { choice -> update { it.copy(alertFor = choice) } },
        )
    }
    SettingsRow(
        stringResource(Res.string.settings_message_text),
        stringResource(Res.string.settings_message_text_desc),
        stackOnCompact = true,
    ) {
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.settings_message_text_always) to MessageTextShown.ALWAYS,
                stringResource(Res.string.settings_message_text_unlocked) to MessageTextShown.NOT_ON_LOCK_SCREEN,
                stringResource(Res.string.settings_message_text_never) to MessageTextShown.NEVER,
            ),
            selected = notifications.messageText,
            onSelect = { choice -> update { it.copy(messageText = choice) } },
        )
    }
}
