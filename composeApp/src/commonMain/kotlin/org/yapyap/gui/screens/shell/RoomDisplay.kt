package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountRole
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_role_admin
import yapyap.composeapp.generated.resources.account_role_member
import yapyap.composeapp.generated.resources.account_role_owner
import yapyap.composeapp.generated.resources.presence_offline
import yapyap.composeapp.generated.resources.presence_online
import yapyap.composeapp.generated.resources.presence_unknown

/** A named room or one with more than two members is shown as a group; anything else is a direct chat. */
fun RoomDetails.isGroup(): Boolean = members.size > 2 || name.isNotBlank()

@Composable
fun availabilityText(label: AvailabilityLabel): String = when (label) {
    AvailabilityLabel.ONLINE -> stringResource(Res.string.presence_online)
    AvailabilityLabel.OFFLINE -> stringResource(Res.string.presence_offline)
    AvailabilityLabel.UNKNOWN -> stringResource(Res.string.presence_unknown)
}

@Composable
fun accountRoleText(role: AccountRole): String = when (role) {
    AccountRole.MEMBER -> stringResource(Res.string.account_role_member)
    AccountRole.ADMIN -> stringResource(Res.string.account_role_admin)
    AccountRole.OWNER -> stringResource(Res.string.account_role_owner)
}
