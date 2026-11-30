package org.yapyap.gui.screens.setup

import kotlinx.coroutines.CoroutineScope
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

/** What a previewed invite carries. */
sealed interface SponsorInvite {
    data class NewAccount(val displayName: String) : SponsorInvite
    data class AddDevice(val deviceType: DeviceType) : SponsorInvite
}

/** Why the last inspect or sponsor attempt did not go through. */
sealed interface SponsorError {
    /** The pasted text is not base64 at all; distinct from a core refusal so a report says which layer fired. */
    data object BadShape : SponsorError

    /** The core refused the invite; [text] is user copy. */
    data class Refused(val text: String) : SponsorError

    /** Infrastructure failure; the input is kept so the user can retry. [detail] is null when the cause had no message. */
    data class Failed(val detail: String?) : SponsorError
}

sealed interface SponsorUiState {
    data class Idle(val error: SponsorError? = null) : SponsorUiState
    data object Inspecting : SponsorUiState
    data class Previewed(
        val invite: SponsorInvite,
        val grantAdmin: Boolean = false,
        val error: SponsorError? = null,
    ) : SponsorUiState

    data class Submitting(val invite: SponsorInvite, val grantAdmin: Boolean) : SponsorUiState
}

/**
 * Sponsor-side invite flow (S3, paste variant): inspect a pasted code, then sponsor it. Inspecting
 * is a pure decode; nothing is written until [submit].
 */
class SponsorController(
    private val scope: CoroutineScope,
    private val onboarding: OnboardingService,
) {
    private val _state = MutableStateFlow<SponsorUiState>(SponsorUiState.Idle())
    val state: StateFlow<SponsorUiState> = _state.asStateFlow()

    private var inspected: ByteArray? = null

    /** The pasted text changed: whatever was previewed or failed no longer applies. */
    fun codeChanged() {
        inspected = null
        _state.value = SponsorUiState.Idle()
    }

    fun inspect(code: String) {
        val bytes = Base64Encoder.decode(code)
        if (bytes == null) {
            _state.value = SponsorUiState.Idle(SponsorError.BadShape)
            return
        }
        _state.value = SponsorUiState.Inspecting
        scope.launch {
            val result = runGuarded { onboarding.inspectInvite(bytes) }
            _state.value = result.fold(
                onSuccess = { res ->
                    when (res) {
                        is InspectInviteResult.NewAccount -> {
                            inspected = bytes
                            SponsorUiState.Previewed(SponsorInvite.NewAccount(res.displayName))
                        }

                        is InspectInviteResult.AddDevice -> {
                            inspected = bytes
                            SponsorUiState.Previewed(SponsorInvite.AddDevice(res.deviceType))
                        }

                        is InspectInviteResult.Refused ->
                            SponsorUiState.Idle(SponsorError.Refused(RefusalText.sponsor(res.reason)))
                    }
                },
                onFailure = { SponsorUiState.Idle(SponsorError.Failed(it.message)) },
            )
        }
    }

    fun setGrantAdmin(grantAdmin: Boolean) {
        _state.update { if (it is SponsorUiState.Previewed) it.copy(grantAdmin = grantAdmin) else it }
    }

    /** Sponsors the previewed invite; [onSponsored] runs on success with what the core reports. */
    fun submit(onSponsored: (grantAdmin: Boolean, outcome: SponsorOutcome.Sponsored) -> Unit) {
        val current = _state.value as? SponsorUiState.Previewed ?: return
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
