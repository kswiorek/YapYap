package org.yapyap

import androidx.compose.runtime.SideEffect
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import kotlin.test.Test
import kotlin.test.assertSame

class NodeRunTest {
    @Test
    fun currentRun_nodeRestartsWhileNothingIsDrawn_hasTheNewRuntime() = runTest {
        val node = FakeOrchestrator()
        node.state.value = OrchestratorState.Running
        val first = node.currentRuntime
        val second = FakeOrchestratorRuntime()
        var drawn: OrchestratorRuntime? = null
        TestScene(this, 10, 10) {
            val runtime = currentRun(node).value.runtime
            SideEffect { drawn = runtime?.getOrNull() }
        }.use { scene ->
            scene.settle()
            assertSame(first, drawn)

            for (state in listOf(OrchestratorState.Stopping, OrchestratorState.Stopped, OrchestratorState.Starting)) {
                node.state.value = state
                runCurrent()
            }
            node.currentRuntime = second
            node.state.value = OrchestratorState.Running
            runCurrent()

            scene.settle()
            assertSame(second, drawn)
        }
    }
}
