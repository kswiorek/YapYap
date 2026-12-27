package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession

/**
 * Says that the system blocks this app's notifications, and opens the system screen that allows them; nothing while
 * they are allowed. Only Android draws it: it stops showing its permission dialog after two refusals, and the app's own
 * switches then do nothing.
 */
@Composable
expect fun BlockedNotificationsRow(session: YapSession)
