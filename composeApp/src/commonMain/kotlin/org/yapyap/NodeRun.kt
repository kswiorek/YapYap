package org.yapyap

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.map
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime

/** The node's [state], with this run's [runtime] (or why there is none) while it is Running and null otherwise. */
internal data class NodeRun(val state: OrchestratorState, val runtime: Result<OrchestratorRuntime>?)

/**
 * What [orch]'s node is doing now. Each start builds a new runtime and the one before it is dead, but a phone may draw
 * no frame while the app is off screen: a node that restarts then was Running at the last frame and is Running at the
 * next. So the runtime is read with every state, drawn or not, and is never kept for as long as the state looks the same.
 */
@Composable
internal fun currentRun(orch: Orchestrator): State<NodeRun> =
    remember(orch) { orch.state.map { runOf(orch, it) } }.collectAsState(runOf(orch, orch.state.value))

private fun runOf(orch: Orchestrator, state: OrchestratorState): NodeRun =
    NodeRun(state, if (state == OrchestratorState.Running) runGuarded { orch.runtime() } else null)
