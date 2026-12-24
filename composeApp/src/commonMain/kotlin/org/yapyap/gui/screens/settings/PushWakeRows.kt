package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/**
 * The Notifications pane's rows for how this device is woken by push (docs/modules/mobile/push-notifications.md §2), under
 * the background mode while it is Push: the method, the push gateway, the UnifiedPush app and where it all stands.
 * Shown where `Capabilities.pushNotifications` is set, Android; the platforms that register for no push draw nothing.
 */
@Composable
expect fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime)
