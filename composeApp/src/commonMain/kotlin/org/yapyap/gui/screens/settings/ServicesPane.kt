package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.ice_server_remove
import yapyap.composeapp.generated.resources.ice_server_remove_body
import yapyap.composeapp.generated.resources.ice_server_remove_title
import yapyap.composeapp.generated.resources.ice_server_toast_configured
import yapyap.composeapp.generated.resources.ice_server_toast_removed
import yapyap.composeapp.generated.resources.push_gateway_disable
import yapyap.composeapp.generated.resources.push_gateway_disable_body
import yapyap.composeapp.generated.resources.push_gateway_disable_title
import yapyap.composeapp.generated.resources.push_gateway_toast_configured
import yapyap.composeapp.generated.resources.push_gateway_toast_disabled
import yapyap.composeapp.generated.resources.services_ice_server
import yapyap.composeapp.generated.resources.services_intro
import yapyap.composeapp.generated.resources.services_push_gateway
import yapyap.composeapp.generated.resources.settings_nav_services

/**
 * Settings → Services: what this device hosts for its network, kept in `services.toml` in the data directory. Shown
 * where `Capabilities.hostsServices` is set: the desktop.
 */
@Composable
fun ServicesPane(session: YapSession, runtime: OrchestratorRuntime) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) {
        ServicesController(scope, runtime.hosting) { notice -> scope.launch { toast(session, notice) } }
    }
    val state by controller.state.collectAsState()
    val services by runtime.hosting.services.collectAsState()
    val gatewayStatus by runtime.push.localGatewayStatus.collectAsState()
    val prefs by session.prefsController.prefs.collectAsState()
    val readable by runtime.hosting.fileReadable.collectAsState()
    // The core refuses every change of a file it can't read.
    val editable = !LocalReadOnly.current && readable

    PaneTitle(stringResource(Res.string.settings_nav_services))
    BasicText(
        stringResource(Res.string.services_intro),
        style = yapType.bodySm.copy(color = yapColors.textMuted),
    )
    if (!readable) InlineError(RefusalText.hostingText(HostingRefusal.FileUnreadable))
    // Null until the file has been read: nothing is known to show.
    services?.let { hosted ->
        SectionLabel(stringResource(Res.string.services_push_gateway))
        PushGatewaySection(
            configured = hosted.pushGateway,
            status = gatewayStatus,
            timestamps24h = prefs.chat.timestamps24h,
            busy = state.busy,
            editable = editable,
            controller = controller,
        )
        SectionLabel(stringResource(Res.string.services_ice_server))
        IceServerSection(hosted.iceServer, state.busy, editable, controller)
    }

    state.gatewayForm?.let { form ->
        SettingsDialog { GatewaySetupDialog(form, state.busy, controller, session, scope) }
    }
    state.iceServerForm?.let { form ->
        SettingsDialog { IceServerDialog(form, state.busy, controller) }
    }
    state.confirmingRemoval?.let { service ->
        SettingsDialog { ConfirmRemoval(service, controller) }
    }
}

@Composable
private fun SectionLabel(text: String) {
    BasicText(
        text.uppercase(),
        style = yapType.headingXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun ConfirmRemoval(service: HostedService, controller: ServicesController) {
    val gateway = service == HostedService.PushGateway
    ConfirmDialog(
        title = stringResource(
            if (gateway) Res.string.push_gateway_disable_title else Res.string.ice_server_remove_title,
        ),
        body = stringResource(if (gateway) Res.string.push_gateway_disable_body else Res.string.ice_server_remove_body),
        confirmLabel = stringResource(if (gateway) Res.string.push_gateway_disable else Res.string.ice_server_remove),
        onConfirm = controller::confirmRemoval,
        onCancel = controller::cancelRemoval,
    )
}

private suspend fun toast(session: YapSession, notice: ServicesNotice) {
    when (notice) {
        is ServicesNotice.Saved -> session.showToast(
            getString(
                when (notice.service) {
                    HostedService.PushGateway -> Res.string.push_gateway_toast_configured
                    HostedService.IceServer -> Res.string.ice_server_toast_configured
                },
            ),
            ToastKind.Success,
        )

        is ServicesNotice.Removed -> session.showToast(
            getString(
                when (notice.service) {
                    HostedService.PushGateway -> Res.string.push_gateway_toast_disabled
                    HostedService.IceServer -> Res.string.ice_server_toast_removed
                },
            ),
            ToastKind.Success,
        )

        is ServicesNotice.Refused -> session.showToast(RefusalText.hosting(notice.reason), ToastKind.Error)
        is ServicesNotice.Failed -> session.showToast(notice.message, ToastKind.Error)
    }
}
