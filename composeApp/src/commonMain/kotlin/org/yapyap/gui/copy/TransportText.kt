package org.yapyap.gui.copy

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.routing.router.RecoveryAction
import org.yapyap.routing.router.TransportProblem
import org.yapyap.routing.router.TransportProblemKind
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.transport_action_reconnecting
import yapyap.composeapp.generated.resources.transport_action_refreshing
import yapyap.composeapp.generated.resources.transport_action_resetting
import yapyap.composeapp.generated.resources.transport_action_restarting
import yapyap.composeapp.generated.resources.transport_problem_other
import yapyap.composeapp.generated.resources.transport_problem_relays

/** Transport recovery actions and problems → user-facing copy (same rule as [RefusalText]). */
object TransportText {
    @Composable
    fun action(action: RecoveryAction): String = when (action) {
        RecoveryAction.RECONNECTING -> stringResource(Res.string.transport_action_reconnecting)
        RecoveryAction.RESTARTING -> stringResource(Res.string.transport_action_restarting)
        RecoveryAction.REFRESHING_DIRECTORY -> stringResource(Res.string.transport_action_refreshing)
        RecoveryAction.RESETTING_ENTRY_RELAYS -> stringResource(Res.string.transport_action_resetting)
    }

    @Composable
    fun problem(problem: TransportProblem): String = when (problem.kind) {
        TransportProblemKind.RELAYS_UNREACHABLE -> stringResource(Res.string.transport_problem_relays, problem.detail)
        TransportProblemKind.OTHER -> stringResource(Res.string.transport_problem_other, problem.detail)
    }
}
