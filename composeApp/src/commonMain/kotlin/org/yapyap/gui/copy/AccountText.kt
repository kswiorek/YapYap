package org.yapyap.gui.copy

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.protocol.ShownStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.presence_away
import yapyap.composeapp.generated.resources.presence_offline
import yapyap.composeapp.generated.resources.presence_online
import yapyap.composeapp.generated.resources.status_choose_away
import yapyap.composeapp.generated.resources.status_choose_offline
import yapyap.composeapp.generated.resources.status_choose_online

/** An account's status → user-facing copy (same rule as [RefusalText]). */
object AccountText {
    @Composable
    fun availability(status: ShownStatus): String = when (status) {
        ShownStatus.ONLINE -> stringResource(Res.string.presence_online)
        ShownStatus.AWAY -> stringResource(Res.string.presence_away)
        ShownStatus.OFFLINE -> stringResource(Res.string.presence_offline)
    }

    /** What choosing [status] for oneself does. */
    @Composable
    fun statusChoice(status: ShownStatus): String = when (status) {
        ShownStatus.ONLINE -> stringResource(Res.string.status_choose_online)
        ShownStatus.AWAY -> stringResource(Res.string.status_choose_away)
        ShownStatus.OFFLINE -> stringResource(Res.string.status_choose_offline)
    }
}
