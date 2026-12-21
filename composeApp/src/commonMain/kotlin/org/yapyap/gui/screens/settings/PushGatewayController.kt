package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.push.FcmGatewayPublicConfig
import org.yapyap.orchestrator.runtime.push.PushService

/**
 * The push gateway pane's actions (docs/mobile/push-notifications.md, P8): the Firebase setup form with its checks
 * before anything is sent, turning the gateway to WebPush only, and turning it off, each of the last two after the
 * user confirms. One call at a time. A refused setup keeps the form open with the refusal in it; every other outcome
 * goes to [onNotice].
 */
class PushGatewayController(
    private val scope: CoroutineScope,
    private val push: PushService,
    private val onNotice: (GatewayNotice) -> Unit,
) {
    private val _state = MutableStateFlow(PushGatewayUiState())
    val state: StateFlow<PushGatewayUiState> = _state.asStateFlow()

    /** Opens the setup form, filled with [current], the identifiers this gateway publishes now, if any. */
    fun openSetup(current: FcmGatewayPublicConfig?) {
        _state.update {
            it.copy(
                form = GatewayForm(
                    projectId = current?.projectId.orEmpty(),
                    applicationId = current?.applicationId.orEmpty(),
                    apiKey = current?.apiKey.orEmpty(),
                    gcmSenderId = current?.gcmSenderId.orEmpty(),
                ),
            )
        }
    }

    fun closeSetup() {
        if (_state.value.busy) return
        _state.update { it.copy(form = null) }
    }

    /** Changes the open form; an edit clears the last refusal, which was about what it held. */
    fun edit(change: (GatewayForm) -> GatewayForm) {
        _state.update { state -> state.copy(form = state.form?.let { change(it).copy(refusal = null) }) }
    }

    /** Fills the identifiers from [json], a `google-services.json`, or marks it unreadable. */
    fun fillFromGoogleServices(json: String) {
        val config = FirebaseFiles.googleServicesConfig(json)
        edit { form ->
            if (config == null) {
                form.copy(googleServicesUnreadable = true)
            } else {
                form.copy(
                    projectId = config.projectId,
                    applicationId = config.applicationId,
                    apiKey = config.apiKey,
                    gcmSenderId = config.gcmSenderId,
                    googleServicesUnreadable = false,
                )
            }
        }
    }

    /** Sends the form once it is [GatewayForm.complete]; it closes when the core took it. */
    fun submit() {
        val form = _state.value.form ?: return
        if (!form.complete) return
        run(
            call = {
                push.configureFcmGateway(
                    projectId = form.projectId.trim(),
                    applicationId = form.applicationId.trim(),
                    apiKey = form.apiKey.trim(),
                    gcmSenderId = form.gcmSenderId.trim(),
                    serviceAccountJson = form.serviceAccountJson,
                )
            },
            handle = { outcome ->
                when (outcome) {
                    Outcome.Published -> {
                        _state.update { it.copy(form = null) }
                        onNotice(GatewayNotice.Configured)
                    }

                    is Outcome.Refused -> _state.update { state ->
                        state.copy(form = state.form?.copy(refusal = outcome.reason))
                    }
                }
            },
        )
    }

    /**
     * Runs the gateway for WebPush only: straight from a stopped gateway, and after [GatewayConfirm.DROP_FCM] from one
     * with a Firebase project.
     */
    fun enableVapidOnly() {
        run(
            call = { push.enableVapidOnlyGateway() },
            handle = { outcome ->
                onNotice(
                    when (outcome) {
                        Outcome.Published -> GatewayNotice.VapidOnly
                        is Outcome.Refused -> GatewayNotice.ConfigRefused(outcome.reason)
                    },
                )
            },
        )
    }

    fun ask(confirm: GatewayConfirm) {
        _state.update { it.copy(confirming = confirm) }
    }

    fun cancelConfirm() {
        _state.update { it.copy(confirming = null) }
    }

    fun confirm() {
        val confirming = _state.value.confirming ?: return
        _state.update { it.copy(confirming = null) }
        when (confirming) {
            GatewayConfirm.DROP_FCM -> enableVapidOnly()
            GatewayConfirm.DISABLE -> run(
                call = { push.disableGateway() },
                handle = { outcome ->
                    onNotice(
                        when (outcome) {
                            Outcome.Published -> GatewayNotice.Disabled
                            is Outcome.Refused -> GatewayNotice.PublishRefused(outcome.reason)
                        },
                    )
                },
            )
        }
    }

    private fun <T> run(call: suspend () -> T, handle: (T) -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        scope.launch {
            try {
                runGuarded { call() }
                    .onSuccess(handle)
                    .onFailure { onNotice(GatewayNotice.Failed(it.message)) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }
}
