package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.TrashAlt
import compose.icons.fontawesomeicons.solid.UserMinus
import compose.icons.fontawesomeicons.solid.UserShield
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.identity.DeviceNames
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.DeviceView
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.IdentityStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_ban
import yapyap.composeapp.generated.resources.desc_expand_devices
import yapyap.composeapp.generated.resources.member_device_count
import yapyap.composeapp.generated.resources.settings_admin_only
import yapyap.composeapp.generated.resources.settings_ban
import yapyap.composeapp.generated.resources.settings_ban_body
import yapyap.composeapp.generated.resources.settings_ban_title
import yapyap.composeapp.generated.resources.settings_make_admin
import yapyap.composeapp.generated.resources.settings_member_line
import yapyap.composeapp.generated.resources.settings_nav_members
import yapyap.composeapp.generated.resources.settings_provisional
import yapyap.composeapp.generated.resources.settings_remove
import yapyap.composeapp.generated.resources.settings_remove_admin
import yapyap.composeapp.generated.resources.settings_step_down
import yapyap.composeapp.generated.resources.settings_step_down_body
import yapyap.composeapp.generated.resources.settings_step_down_confirm
import yapyap.composeapp.generated.resources.settings_step_down_title

@Composable
fun MembersPane(session: YapSession, runtime: OrchestratorRuntime) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) { MembersController(scope, session, runtime) }
    val accounts by runtime.identity.accounts.collectAsState()
    val isAdmin by runtime.admin.localIsAdmin.collectAsState()
    val expanded by controller.expanded.collectAsState()
    val banTarget by controller.banTarget.collectAsState()
    val confirmingStepDown by controller.confirmingStepDown.collectAsState()

    PaneTitle(stringResource(Res.string.settings_nav_members))
    if (!isAdmin) {
        BasicText(
            stringResource(Res.string.settings_admin_only),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
        )
    }
    accounts.forEach { account ->
        MemberRow(account, isAdmin, expanded = expanded == account.accountId, controller)
    }

    banTarget?.let { target ->
        SettingsDialog {
            ConfirmDialog(
                title = stringResource(Res.string.settings_ban_title, target.displayName),
                body = stringResource(Res.string.settings_ban_body, target.displayName),
                confirmLabel = stringResource(Res.string.common_ban),
                onConfirm = controller::confirmBan,
                onCancel = controller::cancelBan,
            )
        }
    }
    if (confirmingStepDown) {
        SettingsDialog {
            ConfirmDialog(
                title = stringResource(Res.string.settings_step_down_title),
                body = stringResource(Res.string.settings_step_down_body),
                confirmLabel = stringResource(Res.string.settings_step_down_confirm),
                onConfirm = { accounts.firstOrNull { it.isLocal }?.let { controller.confirmStepDown(it.accountId) } },
                onCancel = controller::cancelStepDown,
            )
        }
    }
}

@Composable
private fun MemberRow(account: AccountView, isAdmin: Boolean, expanded: Boolean, controller: MembersController) {
    val colors = yapColors
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            YapAvatar(account.accountId, account.displayName, size = 32.dp)
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                BasicText(account.displayName, style = yapType.bodySmMedium.copy(color = colors.textDefault))
                BasicText(
                    stringResource(
                        Res.string.settings_member_line,
                        roleLabel(account.role),
                        statusLabel(account.status),
                        pluralStringResource(
                            Res.plurals.member_device_count,
                            account.devices.size,
                            account.devices.size
                        ),
                    ),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                )
            }
            if (account.devices.isNotEmpty()) {
                YapIconButton(
                    icon = if (expanded) FontAwesomeIcons.Solid.ChevronUp else FontAwesomeIcons.Solid.ChevronDown,
                    contentDescription = stringResource(Res.string.desc_expand_devices),
                    onClick = { controller.toggleExpanded(account.accountId) },
                    size = 16.dp,
                )
            }
        }
        if (isAdmin && account.status == IdentityStatus.ACTIVE) MemberAdminActions(account, controller)
        if (expanded) {
            account.devices.sortedBy { it.deviceId.id }.forEach { device ->
                MemberDeviceRow(
                    device,
                    removable = isAdmin && !account.isLocal && account.role != AccountRole.OWNER,
                    controller
                )
            }
        }
    }
}

/**
 * Grant and revoke need an active member or admin; ban needs an active non-owner. The only action
 * on the local account is stepping down. Refusals come back as toasts.
 */
@Composable
private fun MemberAdminActions(account: AccountView, controller: MembersController) {
    val own = account.isLocal
    val owner = account.role == AccountRole.OWNER
    Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            own && account.role == AccountRole.ADMIN -> YapButton(
                stringResource(Res.string.settings_step_down),
                onClick = controller::askStepDown,
                variant = YapButtonVariant.Secondary,
                compact = true,
                icon = FontAwesomeIcons.Solid.UserMinus,
            )

            !own && !owner && account.role == AccountRole.MEMBER -> YapButton(
                stringResource(Res.string.settings_make_admin),
                onClick = { controller.grantAdmin(account.accountId) },
                variant = YapButtonVariant.Secondary,
                compact = true,
                icon = FontAwesomeIcons.Solid.UserShield,
            )

            !own && !owner && account.role == AccountRole.ADMIN -> YapButton(
                stringResource(Res.string.settings_remove_admin),
                onClick = { controller.revokeAdmin(account.accountId) },
                variant = YapButtonVariant.Secondary,
                compact = true,
                icon = FontAwesomeIcons.Solid.UserMinus,
            )
        }
        if (!own && !owner) {
            YapButton(
                stringResource(Res.string.settings_ban),
                onClick = { controller.askBan(account) },
                variant = YapButtonVariant.Danger,
                compact = true,
                icon = FontAwesomeIcons.Solid.Ban,
            )
        }
    }
}

/** One device of another account; [removable] devices carry an admin removal button (own devices live in the Devices pane). */
@Composable
private fun MemberDeviceRow(device: DeviceView, removable: Boolean, controller: MembersController) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().padding(start = 40.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(DeviceNames.from(device.deviceId), style = yapType.bodySm.copy(color = colors.textDefault))
            BasicText(deviceLine(device), style = yapType.bodyXs.copy(color = colors.textMuted))
        }
        if (removable) {
            YapIconButton(
                icon = FontAwesomeIcons.Solid.TrashAlt,
                contentDescription = stringResource(Res.string.settings_remove),
                onClick = { controller.removeDevice(device.deviceId) },
                size = 14.dp,
                tint = colors.danger,
            )
        }
    }
}

@Composable
private fun deviceLine(device: DeviceView): String {
    val base = deviceTypeLabel(device.deviceType) + " · " + statusLabel(device.status)
    return if (device.provisional) base + " · " + stringResource(Res.string.settings_provisional) else base
}
