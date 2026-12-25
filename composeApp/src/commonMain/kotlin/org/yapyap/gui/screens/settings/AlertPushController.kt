package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.gui.state.BusyGuard
import org.yapyap.gui.state.failureMessage
import org.yapyap.gui.state.outcomeAction
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.AlertTargetRefusal
import org.yapyap.orchestrator.runtime.push.PushService
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * The form for the address pasted from Bark.
 *
 * @property refusal why the core refused the last submit.
 */
data class AlertPushForm(val address: String = "", val refusal: AlertTargetRefusal? = null) {
    val parsed: BarkAddress? get() = BarkAddress.parse(address)

    /** Something is typed that is no address of Bark. */
    val malformed: Boolean get() = address.isNotBlank() && parsed == null

    /** The address holds the phone's key, so it is never printed. */
    override fun toString(): String = "AlertPushForm(refusal=$refusal)"
}

/** How a change of the rows ended, for them to tell the user. A refused form shows its refusal itself. */
sealed interface AlertPushNotice {
    data object TurnedOn : AlertPushNotice

    data object TurnedOff : AlertPushNotice

    data class Refused(val reason: GlobalEventRefusal) : AlertPushNotice

    /** The call threw: an infrastructure failure, with its message or the fallback text. */
    data class Failed(val message: String) : AlertPushNotice
}

/**
 * @property form the dialog, open while not null.
 * @property busy a call is under way; nothing else is taken until it ends.
 */
data class AlertPushUiState(val form: AlertPushForm? = null, val busy: Boolean = false)

/** Turns the notifications another app shows for YapYap on and off. One call at a time. */
class AlertPushController(
    scope: CoroutineScope,
    private val push: PushService,
    private val onNotice: (AlertPushNotice) -> Unit,
) {
    private val _state = MutableStateFlow(AlertPushUiState())
    val state: StateFlow<AlertPushUiState> = _state.asStateFlow()
    private val actions = BusyGuard(scope, MutableStateFlow(false)) { running -> _state.update { it.copy(busy = running) } }

    fun openForm() = _state.update { it.copy(form = AlertPushForm()) }

    fun closeForm() {
        if (_state.value.busy) return
        _state.update { it.copy(form = null) }
    }

    /** Changes the address; an edit clears the last refusal, which was about the old one. */
    fun edit(address: String) = _state.update { state -> state.copy(form = state.form?.let { AlertPushForm(address) }) }

    /** Tries the address out and registers it, with [title] and [body] as what each notification says. */
    fun submit(title: String, body: String) {
        val address = _state.value.form?.parsed ?: return
        actions.run {
            outcomeAction(
                call = { push.registerAlertTarget(address.endpoint(title, body)) },
                onFailure = ::failed,
                onRefused = { reason -> _state.update { it.copy(form = it.form?.copy(refusal = reason)) } },
                onPublished = {
                    _state.update { it.copy(form = null) }
                    onNotice(AlertPushNotice.TurnedOn)
                },
            )
        }
    }

    fun turnOff() {
        actions.run {
            outcomeAction(
                call = push::clearPushTarget,
                onFailure = ::failed,
                onRefused = { onNotice(AlertPushNotice.Refused(it)) },
                onPublished = { onNotice(AlertPushNotice.TurnedOff) },
            )
        }
    }

    private suspend fun failed(error: Throwable) {
        onNotice(AlertPushNotice.Failed(failureMessage(error, Res.string.toast_op_failed)))
    }
}
