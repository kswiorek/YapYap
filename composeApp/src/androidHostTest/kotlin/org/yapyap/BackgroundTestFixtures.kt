package org.yapyap

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.config.AvailableUpdate
import org.yapyap.media.Media
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.SetupResult
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.admin.AdminService
import org.yapyap.orchestrator.runtime.call.CallService
import org.yapyap.orchestrator.runtime.config.ConfigService
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.push.PushService
import org.yapyap.orchestrator.runtime.room.RoomService
import org.yapyap.orchestrator.runtime.space.SpaceService
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.NodeActivity
import org.yapyap.routing.router.RelayStatus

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

    override suspend fun resetApp(keepOwnerFiles: Boolean) {
        error("not used by the background runner")
    }

    override suspend fun relayStatus(): RelayStatus = error("not used by the background runner")

    override suspend fun exportLog(save: suspend (FileSource) -> Boolean): Boolean =
        error("not used by the background runner")

    /** What [runtime] says the node is busy with. */
    val activity = MutableStateFlow(NodeActivity())

    override fun runtime(): OrchestratorRuntime = ActivityRuntime(activity)
}

/** An [OrchestratorRuntime] that is only its [activity]. */
private class ActivityRuntime(override val activity: StateFlow<NodeActivity>) : OrchestratorRuntime {
    override val messaging: MessagingService get() = error("not used by the background runner")
    override val config: ConfigService get() = error("not used by the background runner")
    override val onboarding: OnboardingService get() = error("not used by the background runner")
    override val identity: IdentityService get() = error("not used by the background runner")
    override val rooms: RoomService get() = error("not used by the background runner")
    override val files: FileTransferService get() = error("not used by the background runner")
    override val admin: AdminService get() = error("not used by the background runner")
    override val account: AccountService get() = error("not used by the background runner")
    override val calls: CallService get() = error("not used by the background runner")
    override val spaces: SpaceService get() = error("not used by the background runner")
    override val friends: FriendService get() = error("not used by the background runner")
    override val media: Media get() = error("not used by the background runner")
    override val push: PushService get() = error("not used by the background runner")
    override val hosting: HostingService get() = error("not used by the background runner")
    override val updates: StateFlow<AvailableUpdate?> get() = error("not used by the background runner")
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
