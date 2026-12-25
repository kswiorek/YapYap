package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/**
 * The Notifications pane's rows for how this device is woken by push (docs/modules/mobile/push-notifications.md §2), under
 * the background mode while it is Push: the method, the push gateway, the UnifiedPush app and where it all stands.
 * On iOS, which no push of ours can wake, they set up the app that tells the user instead. Shown where
 * `Capabilities.pushNotifications` is set, the phones; the desktop registers for no push and draws nothing.
 */
@Composable
expect fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime)
