package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/** The desktop registers for no push: its node stays up, and it may run a push gateway for the phones instead. */
@Composable
actual fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime) = Unit
