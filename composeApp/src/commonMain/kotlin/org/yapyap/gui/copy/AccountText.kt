package org.yapyap.gui.copy

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.AccountRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_role_admin
import yapyap.composeapp.generated.resources.account_role_member
import yapyap.composeapp.generated.resources.account_role_owner
import yapyap.composeapp.generated.resources.presence_offline
import yapyap.composeapp.generated.resources.presence_online
import yapyap.composeapp.generated.resources.presence_unknown

/** An account's availability and role → user-facing copy (same rule as [RefusalText]). */
object AccountText {
    @Composable
    fun availability(label: AvailabilityLabel): String = when (label) {
        AvailabilityLabel.ONLINE -> stringResource(Res.string.presence_online)
        AvailabilityLabel.OFFLINE -> stringResource(Res.string.presence_offline)
        AvailabilityLabel.UNKNOWN -> stringResource(Res.string.presence_unknown)
    }

    @Composable
    fun role(role: AccountRole): String = when (role) {
        AccountRole.MEMBER -> stringResource(Res.string.account_role_member)
        AccountRole.ADMIN -> stringResource(Res.string.account_role_admin)
        AccountRole.OWNER -> stringResource(Res.string.account_role_owner)
    }
}
