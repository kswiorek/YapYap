package org.yapyap.gui.screens.setup

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.onboarding.InspectInviteResult
import org.yapyap.orchestrator.runtime.onboarding.OnboardingService
import org.yapyap.orchestrator.runtime.onboarding.SponsorOutcome
import org.yapyap.protocol.DeviceType

/** What a checked invite carries. */
sealed interface SponsorInvite {
    data class NewAccount(val displayName: String) : SponsorInvite
    data class AddDevice(val deviceType: DeviceType) : SponsorInvite
}

/** Why the last inspect or sponsor attempt did not go through. */
sealed interface SponsorError {
    /** The pasted text is not an invite code at all; distinct from a core refusal so a report says which layer fired. */
    data object BadShape : SponsorError

    /** The core refused the invite; [text] is user copy. */
    data class Refused(val text: String) : SponsorError

    /** Infrastructure failure; the input is kept so the user can retry. [detail] is null when the cause had no message. */
    data class Failed(val detail: String?) : SponsorError
}

sealed interface SponsorUiState {
    data class Idle(val error: SponsorError? = null) : SponsorUiState
    data object Inspecting : SponsorUiState
    data class Checked(
        val invite: SponsorInvite,
        val grantAdmin: Boolean = false,
        val error: SponsorError? = null,
    ) : SponsorUiState

    data class Submitting(val invite: SponsorInvite, val grantAdmin: Boolean) : SponsorUiState
}

/**
 * Sponsor-side invite flow (S3, paste variant): the pasted code is checked at once, and a
 * code that checks out can be sponsored. Inspecting is a pure decode; nothing is written until [submit].
 */
class SponsorController(
    private val scope: CoroutineScope,
    private val onboarding: OnboardingService,
) {
    private val _state = MutableStateFlow<SponsorUiState>(SponsorUiState.Idle())
    val state: StateFlow<SponsorUiState> = _state.asStateFlow()

    private var inspected: ByteArray? = null
    private var inspecting: Job? = null

    /**
     * The pasted text changed: whatever was checked or failed no longer applies, and the new text is checked.
     * A blank field is simply empty, not an error. Ignored while
     * a sponsor is under way, whose code the field still shows.
     */
    fun codeChanged(code: String) {
        if (_state.value is SponsorUiState.Submitting) return
        inspecting?.cancel()
        inspected = null
        if (code.isBlank()) {
            _state.value = SponsorUiState.Idle()
            return
        }
        _state.value = SponsorUiState.Inspecting
        inspecting = scope.launch {
            val bytes = InviteCodec.decode(code)
            val next = if (bytes == null) SponsorUiState.Idle(SponsorError.BadShape) else inspect(bytes)
            // A check the core cannot interrupt may finish after a newer edit: only the latest one lands.
            ensureActive()
            inspected = bytes.takeIf { next is SponsorUiState.Checked }
            _state.value = next
        }
    }

    /** What the core makes of the invite [bytes]: the newcomer it carries, or why it cannot be sponsored. */
    private suspend fun inspect(bytes: ByteArray): SponsorUiState =
        runGuarded { onboarding.inspectInvite(bytes) }.fold(
            onSuccess = { res ->
                when (res) {
                    is InspectInviteResult.NewAccount -> SponsorUiState.Checked(SponsorInvite.NewAccount(res.displayName))
                    is InspectInviteResult.AddDevice -> SponsorUiState.Checked(SponsorInvite.AddDevice(res.deviceType))

                    is InspectInviteResult.Refused ->
                        SponsorUiState.Idle(SponsorError.Refused(RefusalText.sponsor(res.reason)))
                }
            },
            onFailure = { SponsorUiState.Idle(SponsorError.Failed(it.message)) },
        )

    fun setGrantAdmin(grantAdmin: Boolean) {
        _state.update { if (it is SponsorUiState.Checked) it.copy(grantAdmin = grantAdmin) else it }
    }

    /** Sponsors the checked invite; [onSponsored] runs on success with what the core reports. */
    fun submit(onSponsored: (grantAdmin: Boolean, outcome: SponsorOutcome.Sponsored) -> Unit) {
        val current = _state.value as? SponsorUiState.Checked ?: return
        val bytes = inspected ?: return
        _state.value = SponsorUiState.Submitting(current.invite, current.grantAdmin)
        scope.launch {
            val result = runGuarded { onboarding.sponsorNewcomer(bytes, current.grantAdmin) }
            val failure = result.fold(
                onSuccess = { outcome ->
                    when (outcome) {
                        is SponsorOutcome.Sponsored -> {
                            onSponsored(current.grantAdmin, outcome)
                            null
                        }

                        is SponsorOutcome.Refused -> SponsorError.Refused(RefusalText.sponsor(outcome.reason))
                    }
                },
                onFailure = { SponsorError.Failed(it.message) },
            )
            if (failure != null) _state.value = current.copy(error = failure)
        }
    }
}
