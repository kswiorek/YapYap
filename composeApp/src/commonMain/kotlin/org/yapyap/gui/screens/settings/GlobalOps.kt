package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventOutcome
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * Runs a global-event [op] and toasts how it went: the refusal when refused, the failure message
 * when it throws, and [success] (when given) when it was published.
 */
fun CoroutineScope.launchGlobalOp(session: YapSession, success: StringResource?, op: suspend () -> GlobalEventOutcome) {
    launch {
        runGuarded { op() }
            .onSuccess { outcome ->
                when (outcome) {
                    GlobalEventOutcome.Published -> success?.let { session.showToast(getString(it), ToastKind.Success) }
                    is GlobalEventOutcome.Refused -> session.showToast(
                        RefusalText.global(outcome.reason),
                        ToastKind.Error
                    )
                }
            }
            .onFailure { session.showToast(it.message ?: getString(Res.string.toast_op_failed), ToastKind.Error) }
    }
}
