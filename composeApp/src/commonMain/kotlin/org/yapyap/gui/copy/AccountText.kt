package org.yapyap.gui.copy

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.presence_offline
import yapyap.composeapp.generated.resources.presence_online
import yapyap.composeapp.generated.resources.presence_unknown

/** An account's availability → user-facing copy (same rule as [RefusalText]). */
object AccountText {
    @Composable
    fun availability(label: AvailabilityLabel): String = when (label) {
        AvailabilityLabel.ONLINE -> stringResource(Res.string.presence_online)
        AvailabilityLabel.OFFLINE -> stringResource(Res.string.presence_offline)
        AvailabilityLabel.UNKNOWN -> stringResource(Res.string.presence_unknown)
    }
}
