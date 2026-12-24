package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/** iOS registers for no push yet: APNs comes with iOS (docs/modules/mobile/plan.md, phases 10–13). */
@Composable
actual fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime) = Unit
