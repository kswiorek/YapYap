package org.yapyap

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.routing.router.NodeActivity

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
