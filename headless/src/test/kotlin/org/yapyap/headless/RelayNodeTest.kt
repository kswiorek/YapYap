package org.yapyap.headless

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.BootPhase
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.ResetReason
import org.yapyap.orchestrator.SetupIntent
import org.yapyap.orchestrator.SetupResult
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.yapyap.routing.router.RelayStatus

class RelayNodeTest {
    private val invite = byteArrayOf(1, 2, 3, 4, 5)

    private inner class FakeOrchestrator(private val fresh: Boolean) : Orchestrator {
        val setups = mutableListOf<SetupIntent>()
        var resets = 0
        override val state = MutableStateFlow<OrchestratorState>(OrchestratorState.Created)
        override val onboardingState = MutableStateFlow(OnboardingState.IDLE)
        override val bootProgress: StateFlow<BootProgress> = MutableStateFlow(BootProgress(BootPhase.STARTING, 0, 0))
        override val transportStatus: StateFlow<LocalTransportStatus> =
            MutableStateFlow(LocalTransportStatus.Connecting(progress = 0, problem = null))
        override val directLinkStatus: StateFlow<DirectLinkStatus> = MutableStateFlow(DirectLinkStatus.UNAVAILABLE)

        override suspend fun relayStatus(): RelayStatus? =
            RelayStatus(heldMessages = 3, heldBytes = 5_000, deliveredMessages = 7).takeIf { state.value == OrchestratorState.Running }

        var startFailure: Exception? = null

        override suspend fun start() {
            startFailure?.let {
                state.value = OrchestratorState.Failed(it)
                return
            }
            state.value = if (fresh || resets > 0) OrchestratorState.SetupRequired else OrchestratorState.Running
        }

        override suspend fun stop() {
            state.value = OrchestratorState.Stopped
        }

        override suspend fun completeSetup(intent: SetupIntent): SetupResult {
            setups += intent
            state.value = OrchestratorState.Running
            onboardingState.value = OnboardingState.AWAITING_INTRO
            return SetupResult(inviteBytes = invite, recoveryKey = null)
        }

        var keptOwnerFiles: Boolean? = null

        override suspend fun resetApp(keepOwnerFiles: Boolean) {
            check(state.value !is OrchestratorState.Running) { "resetApp() refuses a running node" }
            resets++
            keptOwnerFiles = keepOwnerFiles
            state.value = OrchestratorState.Stopped
        }

        override suspend fun exportLog(save: suspend (FileSource) -> Boolean): Boolean =
            error("a relay's log goes to the console")

        override fun runtime(): OrchestratorRuntime = error("a relay has no runtime")
    }

    private val announced = mutableListOf<String>()
    private var rebinds = 0
    private var failures = 0

    private fun node(orchestrator: Orchestrator) =
        RelayNode(orchestrator, announce = { announced += it }, onReset = { rebinds++ }, onStop = {}, onFailed = { failures++ })

    @Test
    fun start_fresh_setsUpAsAddedDeviceAndAnnouncesInvite() = runTest {
        val orchestrator = FakeOrchestrator(fresh = true)
        val node = node(orchestrator)

        node.start()

        assertEquals(listOf<SetupIntent>(SetupIntent.AddDeviceToExistingAccount), orchestrator.setups)
        assertTrue(announced.single().contains(Base64.encode(invite)))
        assertTrue(node.handle("invite").contains(Base64.encode(invite)))
    }

    @Test
    fun start_alreadySetUp_announcesNothing() = runTest {
        val orchestrator = FakeOrchestrator(fresh = false)
        val node = node(orchestrator)

        node.start()

        assertTrue(orchestrator.setups.isEmpty())
        assertTrue(announced.isEmpty())
        assertEquals("No onboarding is pending.\n", node.handle("invite"))
    }

    @Test
    fun handle_reset_wipesRebindsAndWaitsForSetupAgain() = runTest {
        val orchestrator = FakeOrchestrator(fresh = false)
        val node = node(orchestrator)
        node.start()

        val reply = node.handle("reset")

        assertEquals(1, orchestrator.resets)
        assertEquals(false, orchestrator.keptOwnerFiles)
        assertEquals(1, rebinds)
        assertEquals(1, orchestrator.setups.size)
        assertTrue(reply.contains(Base64.encode(invite)))
    }

    @Test
    fun handle_reset_thatDoesNotStartAgain_isAnErrorAndEndsTheProcess() = runTest {
        val orchestrator = FakeOrchestrator(fresh = false)
        val node = node(orchestrator)
        node.start()
        orchestrator.startFailure = IllegalStateException("no disk")

        val reply = node.handle("reset")

        assertTrue(reply.startsWith("error:") && "no disk" in reply, reply)
        assertEquals(1, failures)
    }

    @Test
    fun handle_status_namesTheStates() = runTest {
        val node = node(FakeOrchestrator(fresh = false))
        node.start()

        val status = node.handle("status")

        assertTrue(status.contains("state: Running"))
        assertTrue(status.contains("onboarding: IDLE"))
        assertTrue(status.contains("messages held for others: 3 (4 KB)"))
        assertTrue(status.contains("messages delivered since start: 7"))
    }

    @Test
    fun state_inviteExpired_resetsByItself_andKeepsTheOwnersFiles() = runTest {
        val orchestrator = FakeOrchestrator(fresh = false)
        val node = node(orchestrator)
        backgroundScope.launch { node.resetWhenRequired() }

        orchestrator.state.value = OrchestratorState.ResetRequired(ResetReason.ONBOARDING_EXPIRED)
        runCurrent()

        assertEquals(1, orchestrator.resets)
        assertEquals(true, orchestrator.keptOwnerFiles)
    }

    @Test
    fun handle_unknownVerb_isAnError() = runTest {
        assertTrue(node(FakeOrchestrator(fresh = false)).handle("frobnicate").startsWith("error:"))
    }
}
