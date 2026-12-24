package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.gui.state.BusyGuard
import org.yapyap.gui.state.failureMessage
import org.yapyap.gui.state.outcomeAction
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import org.yapyap.orchestrator.runtime.hosting.HostingService
import org.yapyap.protocol.envelopes.FcmClientConfig
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * The services pane's actions: the forms that set up the push gateway (docs/modules/mobile/push-notifications.md §2) and the
 * STUN or TURN server (docs/modules/headless/plan.md §9.2), and removing either once the user confirms. One call at a time. A
 * refused form stays open with the refusal in it; every other outcome goes to [onNotice].
 */
class ServicesController(
    private val scope: CoroutineScope,
    private val hosting: HostingService,
    private val onNotice: (ServicesNotice) -> Unit,
) {
    private val _state = MutableStateFlow(ServicesUiState())
    val state: StateFlow<ServicesUiState> = _state.asStateFlow()
    private val busy = MutableStateFlow(false)
    private val actions = BusyGuard(scope, busy) { running -> _state.update { it.copy(busy = running) } }

    /** Opens the Firebase form, filled with [current], the identifiers set up now, if any. */
    fun openGateway(current: FcmClientConfig?) {
        _state.update {
            it.copy(
                gatewayForm = GatewayForm(
                    projectId = current?.projectId.orEmpty(),
                    applicationId = current?.applicationId.orEmpty(),
                    apiKey = current?.apiKey.orEmpty(),
                    gcmSenderId = current?.gcmSenderId.orEmpty(),
                ),
            )
        }
    }

    /** Opens the server form, filled with [current], the server set up now, if any. */
    fun openIceServer(current: HostedIceServer?) {
        _state.update {
            it.copy(
                iceServerForm = IceServerForm(
                    addresses = current?.urls.orEmpty().joinToString(" "),
                    username = current?.username.orEmpty(),
                    credential = current?.credential.orEmpty(),
                ),
            )
        }
    }

    fun closeForm() {
        if (_state.value.busy) return
        _state.update { it.copy(gatewayForm = null, iceServerForm = null) }
    }

    /** Changes the open Firebase form; an edit clears the last refusal, which was about what it held. */
    fun editGateway(change: (GatewayForm) -> GatewayForm) {
        _state.update { state -> state.copy(gatewayForm = state.gatewayForm?.let { change(it).copy(refusal = null) }) }
    }

    /** Changes the open server form, as [editGateway] does. */
    fun editIceServer(change: (IceServerForm) -> IceServerForm) {
        _state.update { state -> state.copy(iceServerForm = state.iceServerForm?.let { change(it).copy(refusal = null) }) }
    }

    /** Fills the identifiers from [json], a `google-services.json`, or marks it unreadable. */
    fun fillFromGoogleServices(json: String) {
        val config = FirebaseFiles.googleServicesConfig(json)
        editGateway { form ->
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

    /** Sends the Firebase form once it is [GatewayForm.complete]; it closes when the core took it. */
    fun submitGateway() {
        val form = _state.value.gatewayForm ?: return
        if (!form.complete) return
        val config = form.toConfig() ?: return
        save(
            service = HostedService.PushGateway,
            call = { hosting.setPushGateway(config, form.serviceAccountJson) },
            onRefused = { reason ->
                _state.update { it.copy(gatewayForm = it.gatewayForm?.copy(refusal = reason)) }
            },
        )
    }

    /** Sends the server form once it is [IceServerForm.complete]; it closes when the core took it. */
    fun submitIceServer() {
        val form = _state.value.iceServerForm ?: return
        if (!form.complete) return
        save(
            service = HostedService.IceServer,
            call = { hosting.setIceServer(form.toServer()) },
            onRefused = { reason ->
                _state.update { it.copy(iceServerForm = it.iceServerForm?.copy(refusal = reason)) }
            },
        )
    }

    private fun save(
        service: HostedService,
        call: suspend () -> Outcome<HostingRefusal>,
        onRefused: (HostingRefusal) -> Unit,
    ) {
        actions.run {
            outcomeAction(
                call = call,
                onFailure = ::failed,
                onRefused = { onRefused(it) },
                onPublished = {
                    _state.update { it.copy(gatewayForm = null, iceServerForm = null) }
                    onNotice(ServicesNotice.Saved(service))
                },
            )
        }
    }

    /** Asks the user to confirm removing [service]. */
    fun askRemoval(service: HostedService) {
        _state.update { it.copy(confirmingRemoval = service) }
    }

    fun cancelRemoval() {
        _state.update { it.copy(confirmingRemoval = null) }
    }

    fun confirmRemoval() {
        val service = _state.value.confirmingRemoval ?: return
        cancelRemoval()
        actions.run {
            outcomeAction(
                call = {
                    when (service) {
                        HostedService.PushGateway -> hosting.removePushGateway()
                        HostedService.IceServer -> hosting.removeIceServer()
                    }
                },
                onFailure = ::failed,
                onRefused = { onNotice(ServicesNotice.Refused(it)) },
                onPublished = { onNotice(ServicesNotice.Removed(service)) },
            )
        }
    }

    private suspend fun failed(error: Throwable) {
        onNotice(ServicesNotice.Failed(failureMessage(error, Res.string.toast_op_failed)))
    }
}
