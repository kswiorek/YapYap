package org.yapyap.gui.screens.setup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.runtime.onboarding.InspectInviteResult
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.onboarding.SponsorOutcome
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class SponsorControllerTest {
    private val newcomer = byteArrayOf(1, 2, 3)
    private val device = byteArrayOf(4, 5, 6)
    private val newcomerCode = Base64Encoder.encode(newcomer)
    private val deviceCode = Base64Encoder.encode(device)

    /** Answers by invite: [newcomer] is a new account, anything else a desktop device. A [gate] holds the answer back. */
    private class FakeOnboarding : OnboardingService {
        var gate: CompletableDeferred<Unit>? = null

        override val newcomerState: StateFlow<OnboardingState> get() = error("unused")

        override suspend fun inspectInvite(inviteBytes: ByteArray): InspectInviteResult {
            // Like a core check that does not stop when its caller is cancelled.
            gate?.let { withContext(NonCancellable) { it.await() } }
            return if (inviteBytes.contentEquals(byteArrayOf(1, 2, 3))) {
                InspectInviteResult.NewAccount("Ada", AccountId("ada"))
            } else {
                InspectInviteResult.AddDevice(DeviceType.DESKTOP)
            }
        }

        override suspend fun sponsorNewcomer(inviteBytes: ByteArray, admin: Boolean): SponsorOutcome =
            SponsorOutcome.Sponsored(adminGranted = admin)

        override suspend fun newcomerCancelOnboarding() = Unit
    }

    private fun TestScope.controller(onboarding: OnboardingService) = SponsorController(backgroundScope, onboarding)

    /** Lets the check run. */
    private fun TestScope.settle() = runCurrent()

    @Test
    fun codeChanged_validInvite_isCheckedWithoutAPreviewStep() = runTest {
        val controller = controller(FakeOnboarding())

        controller.codeChanged(newcomerCode)
        settle()

        assertEquals(SponsorUiState.Checked(SponsorInvite.NewAccount("Ada")), controller.state.value)
    }

    @Test
    fun codeChanged_duringASlowCheck_theOlderResultNeverLands() = runTest {
        val onboarding = FakeOnboarding()
        val controller = controller(onboarding)
        val gate = CompletableDeferred<Unit>()
        onboarding.gate = gate

        controller.codeChanged(newcomerCode)
        settle()
        onboarding.gate = null
        controller.codeChanged(deviceCode)
        settle()
        // The first check only now comes back, after the newer one already landed.
        gate.complete(Unit)
        runCurrent()

        assertEquals(SponsorUiState.Checked(SponsorInvite.AddDevice(DeviceType.DESKTOP)), controller.state.value)
    }

    @Test
    fun codeChanged_notBase64_reportsBadShape() = runTest {
        val controller = controller(FakeOnboarding())

        controller.codeChanged("not base64 !!")
        settle()

        assertEquals(SponsorUiState.Idle(SponsorError.BadShape), controller.state.value)
    }

    @Test
    fun codeChanged_cleared_isIdleWithoutAnError() = runTest {
        val controller = controller(FakeOnboarding())
        controller.codeChanged("not base64 !!")
        settle()

        controller.codeChanged("  ")
        runCurrent()

        assertEquals(SponsorUiState.Idle(), controller.state.value)
    }

    @Test
    fun submit_afterAutomaticCheck_sponsorsWithTheAdminToggle() = runTest {
        val controller = controller(FakeOnboarding())
        controller.codeChanged(newcomerCode)
        settle()
        controller.setGrantAdmin(true)
        var granted: Boolean? = null

        controller.submit { _, outcome -> granted = outcome.adminGranted }
        settle()

        assertIs<SponsorUiState.Submitting>(controller.state.value)
        assertEquals(true, granted)
    }
}
