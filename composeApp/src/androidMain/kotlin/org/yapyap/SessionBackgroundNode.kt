package org.yapyap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.routing.router.NodeActivity

/** The process's [YapSession] as [BackgroundRunner]'s node. */
class SessionBackgroundNode(private val session: YapSession) : BackgroundNode {
    override val orchestrators: StateFlow<Orchestrator?> get() = session.orchestratorFlow

    override val activity: Flow<NodeActivity> = activityOf(session.orchestratorFlow)

    override fun setWokenByPush(woken: Boolean) = session.setWokenByPush(woken)

    /** On the main thread, like every other caller of [YapSession.start]. */
    override suspend fun startIfStopped(wokenByPush: Boolean) {
        val noted = withContext(Dispatchers.Main) { session.startIfStopped(wokenByPush) }
        if (wokenByPush) noted.join()
    }

    override suspend fun stopNode(stopStillWanted: () -> Boolean) {
        session.stopNode(stopStillWanted)
    }
}
