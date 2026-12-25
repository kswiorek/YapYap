package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/** iOS lets only Apple's push wake an app, which needs a paid account, so another app tells the user instead. */
@Composable
actual fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime) = AlertPushRows(session, runtime)
