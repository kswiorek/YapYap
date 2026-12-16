package org.yapyap.gui.screens.settings

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * Runs a global-event [op] and toasts how it went: the refusal when refused, the failure message
 * when it throws, and [success] (when given) when it was published.
 */
fun CoroutineScope.launchGlobalOp(
    session: YapSession,
    success: StringResource?,
    op: suspend () -> Outcome<GlobalEventRefusal>
) {
    launch {
        runGuarded { op() }
            .onSuccess { outcome ->
                when (outcome) {
                    Outcome.Published -> success?.let { session.showToast(getString(it), ToastKind.Success) }
                    is Outcome.Refused -> session.showToast(
                        RefusalText.global(outcome.reason),
                        ToastKind.Error
                    )
                }
            }
            .onFailure { session.showToast(it.message ?: getString(Res.string.toast_op_failed), ToastKind.Error) }
    }
}
