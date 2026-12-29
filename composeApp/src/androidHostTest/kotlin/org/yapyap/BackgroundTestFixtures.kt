package org.yapyap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.routing.router.NodeActivity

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

    /** Whether what the run finds is news. */
    var wokenByPush = false
        private set

    override fun setWokenByPush(woken: Boolean) {
        wokenByPush = woken
    }

    override suspend fun startIfStopped(wokenByPush: Boolean) {
        if (!running) this.wokenByPush = false
        if (wokenByPush) this.wokenByPush = true
        val created = orchestrators.value == null
        if (created) orchestrators.value = orchestrator
        if (created || orchestrator.state.value == OrchestratorState.Stopped) {
            boots++
            orchestrator.state.value = OrchestratorState.Running
        }
    }

    /** Holds a stop up, as one that takes its time, until it completes. */
    var stopGate: CompletableDeferred<Unit>? = null

    override suspend fun stopNode(stopStillWanted: () -> Boolean) {
        if (orchestrators.value == null || !stopStillWanted()) return
        stopGate?.await()
        stops++
        orchestrator.state.value = OrchestratorState.Stopped
    }
}

/**
 * Records what the runner asks of Android. [serviceRunning] is whether the node service would run now.
 */
class RecordingBackgroundPlatform : BackgroundPlatform {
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

    override fun startNodeService() {
        serviceStarts++
        serviceRunning = true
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
