package org.yapyap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.routing.router.NodeActivity
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionBackgroundNodeTest {

    @Test
    fun activityOf_followsTheNodeOnlyWhileItRuns() = runTest {
        val orchestrator = FakeOrchestrator()
        val orchestrators = MutableStateFlow<Orchestrator?>(null)
        val seen = mutableListOf<NodeActivity>()
        backgroundScope.launch { activityOf(orchestrators).toList(seen) }
        val linked = NodeActivity(linked = true)
        orchestrator.activity.value = linked
        runCurrent()
        orchestrators.value = orchestrator
        runCurrent()
        assertEquals(NodeActivity(), seen.last(), "a node still booting")

        orchestrator.state.value = OrchestratorState.Running
        runCurrent()
        assertEquals(linked, seen.last())

        orchestrator.state.value = OrchestratorState.Stopped
        runCurrent()
        assertEquals(NodeActivity(), seen.last())
    }
}
