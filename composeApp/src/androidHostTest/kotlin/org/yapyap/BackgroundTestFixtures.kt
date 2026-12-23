package org.yapyap

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.SetupResult
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.NodeActivity

/** An [Orchestrator] that is only a [state]: the background runner reads nothing else. */
class FakeOrchestrator : Orchestrator {
    override val state = MutableStateFlow<OrchestratorState>(OrchestratorState.Created)

    override val onboardingState: StateFlow<OnboardingState> get() = error("not used by the background runner")
    override val bootProgress: StateFlow<BootProgress> get() = error("not used by the background runner")
    override val transportStatus: StateFlow<LocalTransportStatus> get() = error("not used by the background runner")
    override val directLinkStatus: StateFlow<DirectLinkStatus> get() = error("not used by the background runner")

    override suspend fun start() {
        error("the fake node moves the state itself")
    }

    override suspend fun stop() {
        error("the fake node moves the state itself")
    }

    override suspend fun completeSetup(intent: SetupIntent): SetupResult = error("not used by the background runner")

    override suspend fun resetApp() {
        error("not used by the background runner")
    }

    override fun runtime(): OrchestratorRuntime = error("not used by the background runner")
}

/**
 * A session's node that boots and stops at once, as [org.yapyap.gui.session.YapSession] would: the first boot creates
 * the node, a later one boots it only if it is Stopped, and a stop happens only if the runner still wants it then.
 * [boots] and [stops] count what happened.
 */
class FakeBackgroundNode : BackgroundNode {
    val orchestrator = FakeOrchestrator()
    override val orchestrators = MutableStateFlow<Orchestrator?>(null)
    override val activity = MutableStateFlow(NodeActivity())
    var boots = 0
        private set
    var stops = 0
        private set

    val running: Boolean get() = orchestrator.state.value == OrchestratorState.Running

    override suspend fun startIfStopped() {
        val created = orchestrators.value == null
        if (created) orchestrators.value = orchestrator
        if (created || orchestrator.state.value == OrchestratorState.Stopped) {
            boots++
            orchestrator.state.value = OrchestratorState.Running
        }
    }

    override suspend fun stopNode(stopStillWanted: () -> Boolean) {
        if (orchestrators.value == null || !stopStillWanted()) return
        stops++
        orchestrator.state.value = OrchestratorState.Stopped
    }
}

/**
 * Records what the runner asks of Android. [refuseService] makes the service start fail as Android 12+ refuses one
 * from the background; [serviceRunning] is whether the node service would run now.
 */
class RecordingBackgroundPlatform : BackgroundPlatform {
    var refuseService = false
    var serviceRunning = false
        private set
    var serviceStarts = 0
        private set
    var periodicSyncScheduled = false
        private set
    var lingers = 0
        private set
    var wakes = 0
        private set
    var processEnded = false
        private set

    override fun startNodeService(): Boolean {
        if (refuseService) return false
        serviceStarts++
        serviceRunning = true
        return true
    }

    override fun stopNodeService() {
        serviceRunning = false
    }

    override fun schedulePeriodicSync() {
        periodicSyncScheduled = true
    }

    override fun cancelPeriodicSync() {
        periodicSyncScheduled = false
    }

    override fun scheduleLinger() {
        lingers++
    }

    override fun cancelLinger() = Unit

    override fun scheduleWake() {
        wakes++
    }

    override fun endProcess() {
        processEnded = true
    }
}
