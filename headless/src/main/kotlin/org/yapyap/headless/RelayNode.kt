package org.yapyap.headless

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import org.yapyap.orchestrator.ResetReason
import org.yapyap.orchestrator.SetupIntent
import kotlin.io.encoding.Base64

/**
 * The relay's lifecycle around its [orchestrator] (docs/modules/headless/plan.md §10): it starts the node and, while it has
 * no account, sets it up at once as a device to be added to its owner's account, [announce]-ing the invite; it answers
 * the control socket's verbs; and it resets itself when the node can only go on from scratch (an invite that expired,
 * a relay removed from its account), which keeps the settings and services its owner wrote. [onReset] runs after a reset wiped the data directory; [onStop] when a client
 * asks the node to stop; [onFailed] when the node could not come back from a reset, and only a new process can help.
 */
internal class RelayNode(
    private val orchestrator: Orchestrator,
    private val announce: (String) -> Unit,
    private val onReset: () -> Unit,
    private val onStop: () -> Unit,
    private val onFailed: () -> Unit,
) {
    private val lock = Mutex()
    private var invite: String? = null

    suspend fun start() = lock.withLock { startLocked() }

    /** Answers one control verb ([ControlVerb.word]). */
    suspend fun handle(command: String): String = when (ControlVerb.of(command)) {
        ControlVerb.INVITE -> inviteText()
        ControlVerb.STATUS -> statusText()
        ControlVerb.STOP -> {
            onStop()
            "Stopping.\n"
        }

        ControlVerb.RESET -> lock.withLock {
            resetLocked(keepOwnerFiles = false)
            when (val state = orchestrator.state.value) {
                is OrchestratorState.Failed -> "error: the relay did not start after the reset: ${state.cause.message}\n"
                else -> "Reset done. ${inviteText()}"
            }
        }

        null -> "error: unknown command '$command'\n"
    }

    /**
     * Resets the node when it asks for it and nobody needs to decide: an onboarding that expired, or this relay removed
     * or banned from its account. Inconsistent storage waits for an operator's `reset --yes`.
     */
    suspend fun resetWhenRequired() {
        orchestrator.state.collect { state ->
            if (state is OrchestratorState.ResetRequired) {
                when (state.reason) {
                    ResetReason.ONBOARDING_EXPIRED, ResetReason.SELF_BANNED -> {
                        announce("The node needs a reset (${state.reason}); resetting.")
                        lock.withLock { resetLocked(keepOwnerFiles = true) }
                    }

                    ResetReason.INCONSISTENT_STORAGE ->
                        announce("The node's storage is inconsistent (${state.details}). Run `yapyap-relay reset --yes`.")
                }
            }
        }
    }

    /** Forgets the invite once onboarding is over. */
    suspend fun followOnboarding() {
        orchestrator.onboardingState.collect { state ->
            if (state == OnboardingState.COMPLETE || state == OnboardingState.TIMED_OUT) lock.withLock { invite = null }
        }
    }

    private suspend fun startLocked() {
        orchestrator.start()
        if (orchestrator.state.value == OrchestratorState.SetupRequired) {
            val result = orchestrator.completeSetup(SetupIntent.AddDeviceToExistingAccount)
            invite = result.inviteBytes?.let { Base64.encode(it) }
            announce(inviteText())
        }
    }

    private suspend fun resetLocked(keepOwnerFiles: Boolean) {
        // A running node refuses the wipe; stop() is a no-op in the states that already allow it.
        orchestrator.stop()
        try {
            orchestrator.resetApp(keepOwnerFiles)
            invite = null
            onReset()
            startLocked()
        } catch (e: Exception) {
            // Stopped and not started again.
            onFailed()
            throw e
        }
        if (orchestrator.state.value is OrchestratorState.Failed) onFailed()
    }

    private fun inviteText(): String {
        val code = invite ?: return "No onboarding is pending.\n"
        return "Scan this invite in YapYap (Add device to your account), or paste the code:\n" +
            terminalQr(code) + code + "\n"
    }

    private suspend fun statusText(): String = buildString {
        appendLine("state: ${orchestrator.state.value}")
        appendLine("onboarding: ${orchestrator.onboardingState.value}")
        appendLine("tor: ${orchestrator.transportStatus.value}")
        appendLine("boot: ${orchestrator.bootProgress.value}")
        orchestrator.relayStatus()?.let {
            appendLine("messages held for others: ${it.heldMessages} (${it.heldBytes / 1024} KB)")
            appendLine("messages delivered since start: ${it.deliveredMessages}")
        }
    }
}
