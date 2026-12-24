package org.yapyap

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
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

/** What the orchestrator there now is busy with while it runs; nothing otherwise. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun activityOf(orchestrators: Flow<Orchestrator?>): Flow<NodeActivity> = orchestrators
    .flatMapLatest { orchestrator ->
        orchestrator?.state?.map { state -> orchestrator.takeIf { state == OrchestratorState.Running } } ?: flowOf(null)
    }
    .flatMapLatest { running ->
        // It may have stopped since.
        running?.let { runGuarded { it.runtime() }.getOrNull() }?.activity ?: flowOf(NodeActivity())
    }
