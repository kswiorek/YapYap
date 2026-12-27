package org.yapyap.gui.screens.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_notif_blocked
import yapyap.composeapp.generated.resources.settings_notif_blocked_desc
import yapyap.composeapp.generated.resources.settings_notif_blocked_failed
import yapyap.composeapp.generated.resources.settings_notif_blocked_open

/** Read again whenever the app comes back to the screen, since the user may have allowed them meanwhile. */
@Composable
actual fun BlockedNotificationsRow(session: YapSession) {
    val context = LocalContext.current
    val focused by session.windowFocused.collectAsState()
    var allowed by remember { mutableStateOf(notificationsAllowed(context)) }
    LaunchedEffect(focused) {
        if (focused) allowed = notificationsAllowed(context)
    }
    if (allowed) return
    SettingsRow(
        stringResource(Res.string.settings_notif_blocked),
        stringResource(Res.string.settings_notif_blocked_desc),
    ) {
        YapButton(
            stringResource(Res.string.settings_notif_blocked_open),
            onClick = { openNotificationSettings(context, session) },
            compact = true,
        )
    }
}

/** Before Android 13 there is no permission, but the user can still turn an app's notifications off. */
private fun notificationsAllowed(context: Context): Boolean =
    NotificationManagerCompat.from(context).areNotificationsEnabled()

private fun openNotificationSettings(context: Context, session: YapSession) {
    val screen = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    runGuarded { context.startActivity(screen) }.onFailure {
        session.scope.launch { session.showToast(getString(Res.string.settings_notif_blocked_failed), ToastKind.Error) }
    }
}
