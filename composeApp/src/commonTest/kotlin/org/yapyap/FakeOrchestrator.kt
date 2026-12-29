package org.yapyap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.gui.state.FakeOrchestratorRuntime
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.SetupResult
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.RelayStatus

/** An [Orchestrator] that is only a [state] and a [currentRuntime]; touching anything else fails. */
class FakeOrchestrator : Orchestrator {
    override val state = MutableStateFlow<OrchestratorState>(OrchestratorState.Created)

    override val onboardingState: StateFlow<OnboardingState> get() = error("not used by this test")
    override val bootProgress: StateFlow<BootProgress> get() = error("not used by this test")
    override val transportStatus: StateFlow<LocalTransportStatus> get() = error("not used by this test")
    override val directLinkStatus: StateFlow<DirectLinkStatus> get() = error("not used by this test")

    override suspend fun start() {
        error("the fake node moves the state itself")
    }

    override suspend fun stop() {
        error("the fake node moves the state itself")
    }

    override suspend fun completeSetup(intent: SetupIntent): SetupResult = error("not used by this test")

    override suspend fun resetApp(keepOwnerFiles: Boolean) {
        error("not used by this test")
    }

    override suspend fun relayStatus(): RelayStatus = error("not used by this test")

    override suspend fun exportLog(save: suspend (FileSource) -> Boolean): Boolean =
        error("not used by this test")

    /** What [runtime] says the node is busy with. */
    val activity = MutableStateFlow(NodeActivity())

    /** The runtime of this run; a test that restarts the node gives it another. */
    var currentRuntime: OrchestratorRuntime = FakeOrchestratorRuntime(activity = activity)

    override fun runtime(): OrchestratorRuntime = currentRuntime
}
