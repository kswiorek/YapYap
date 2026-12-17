package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Copy
import compose.icons.fontawesomeicons.solid.TrashAlt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.identity.DeviceNames
import org.yapyap.gui.screens.setup.copyToClipboard
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_copy_value
import yapyap.composeapp.generated.resources.settings_nav_devices
import yapyap.composeapp.generated.resources.settings_no_devices
import yapyap.composeapp.generated.resources.settings_onion
import yapyap.composeapp.generated.resources.settings_peer_id
import yapyap.composeapp.generated.resources.settings_remove
import yapyap.composeapp.generated.resources.settings_this_device
import yapyap.composeapp.generated.resources.toast_onion_copied
import yapyap.composeapp.generated.resources.toast_peer_copied

@Composable
fun DevicesPane(session: YapSession, runtime: OrchestratorRuntime) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val local by runtime.identity.localAccount.collectAsState()
    PaneTitle(stringResource(Res.string.settings_nav_devices))
    val devices = local?.devices.orEmpty()
    if (devices.isEmpty()) {
        BasicText(stringResource(Res.string.settings_no_devices), style = yapType.bodySm.copy(color = colors.textMuted))
    }
    val peerCopiedMsg = stringResource(Res.string.toast_peer_copied)
    val onionCopiedMsg = stringResource(Res.string.toast_onion_copied)
    devices.forEach { d ->
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                val name = DeviceNames.from(d.deviceId)
                BasicText(
                    if (d.isLocal) stringResource(Res.string.settings_this_device, name) else name,
                    style = yapType.bodySmMedium.copy(color = colors.textDefault),
                )
                CopyLine(
                    label = stringResource(Res.string.settings_peer_id),
                    value = d.deviceId.id,
                    onCopied = { session.showToast(peerCopiedMsg, ToastKind.Success) },
                )
                // The sponsor of a recovery needs this device's onion and port, so both stay visible and copiable.
                d.torEndpoint?.let { endpoint ->
                    CopyLine(
                        label = stringResource(Res.string.settings_onion),
                        value = "${endpoint.onionAddress}:${endpoint.port}",
                        onCopied = { session.showToast(onionCopiedMsg, ToastKind.Success) },
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            if (!LocalReadOnly.current) {
                YapIconButton(
                    icon = FontAwesomeIcons.Solid.TrashAlt,
                    contentDescription = stringResource(Res.string.settings_remove),
                    onClick = {
                        scope.launchGlobalOp(session, success = null) {
                            if (d.isLocal) runtime.account.removeThisDevice() else runtime.account.removeOwnDevice(d.deviceId)
                        }
                    },
                    size = 16.dp,
                    tint = colors.danger,
                )
            }
        }
    }
}

/** A labelled, selectable value with a copy button; [onCopied] runs after the copy (the "copied" toast). */
@Composable
private fun CopyLine(label: String, value: String, onCopied: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            label,
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            modifier = Modifier.width(52.dp),
            maxLines = 1,
        )
        SelectionContainer(Modifier.weight(1f)) {
            BasicText(
                value,
                style = yapType.bodyXs.copy(color = yapColors.textMuted),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        YapIconButton(
            icon = FontAwesomeIcons.Solid.Copy,
            contentDescription = stringResource(Res.string.desc_copy_value, label),
            onClick = {
                copyToClipboard(value)
                onCopied()
            },
            size = 16.dp,
        )
    }
}
