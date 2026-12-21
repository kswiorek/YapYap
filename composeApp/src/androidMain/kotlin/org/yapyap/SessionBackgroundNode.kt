package org.yapyap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.Orchestrator

/** The process's [YapSession] as [BackgroundRunner]'s node. */
class SessionBackgroundNode(private val session: YapSession) : BackgroundNode {
    override val orchestrators: StateFlow<Orchestrator?> get() = session.orchestratorFlow

    /** On the main thread, like every other caller of [YapSession.start]. */
    override suspend fun startIfStopped() {
        withContext(Dispatchers.Main) { session.startIfStopped() }
    }

    override suspend fun stopNode(stopStillWanted: () -> Boolean) {
        session.stopNode(stopStillWanted)
    }
}
