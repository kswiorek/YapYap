package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.TrashAlt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.SettingGroups
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.identity.DeviceNames
import org.yapyap.gui.screens.shell.openUrl
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.log_save
import yapyap.composeapp.generated.resources.settings_data_dir
import yapyap.composeapp.generated.resources.settings_icons
import yapyap.composeapp.generated.resources.settings_icons_desc
import yapyap.composeapp.generated.resources.settings_icons_licence
import yapyap.composeapp.generated.resources.settings_log
import yapyap.composeapp.generated.resources.settings_log_desc
import yapyap.composeapp.generated.resources.settings_nav_advanced
import yapyap.composeapp.generated.resources.settings_no_backend
import yapyap.composeapp.generated.resources.settings_no_offered_ice_servers
import yapyap.composeapp.generated.resources.settings_offered_ice_server_by
import yapyap.composeapp.generated.resources.settings_offered_ice_servers
import yapyap.composeapp.generated.resources.settings_reset_app

private const val ICONS_LICENCE_URL = "https://creativecommons.org/licenses/by/4.0/"

@Composable
fun AdvancedPane(session: YapSession, runtime: OrchestratorRuntime, onResetRequest: () -> Unit) {
    val colors = yapColors
    val settings by runtime.config.settings.collectAsState(initial = emptyList())
    PaneTitle(stringResource(Res.string.settings_nav_advanced))
    LabelValueRow(stringResource(Res.string.settings_data_dir), session.dataDirectory.toString())
    SettingsRow(stringResource(Res.string.settings_log), stringResource(Res.string.settings_log_desc)) {
        YapButton(stringResource(Res.string.log_save), onClick = { session.saveLog() }, compact = true)
    }
    if (settings.isEmpty()) {
        BasicText(stringResource(Res.string.settings_no_backend), style = yapType.bodySm.copy(color = colors.textMuted))
    }
    val grouped = remember(settings) { settings.filter { it.group != SettingGroups.MY_PHONE }.groupBy { it.group } }
    grouped.forEach { (group, rows) ->
        BasicText(
            group.uppercase(),
            style = yapType.headingXs.copy(color = colors.textMuted),
            modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
        )
        rows.forEach { setting ->
            BackendRow(session, runtime, setting)
        }
    }
    NetworkPolicySection(session, runtime)
    OfferedIceServers(runtime)
    SettingsRow(stringResource(Res.string.settings_icons), stringResource(Res.string.settings_icons_desc)) {
        YapButton(stringResource(Res.string.settings_icons_licence), onClick = { openUrl(ICONS_LICENCE_URL) }, compact = true)
    }
    Spacer(Modifier.height(16.dp))
    YapButton(
        stringResource(Res.string.settings_reset_app),
        onClick = onResetRequest,
        variant = YapButtonVariant.Danger,
        icon = FontAwesomeIcons.Solid.TrashAlt,
    )
}

/** The STUN/TURN servers the network's devices offer (docs/modules/headless/plan.md §9.2), whose they are. */
@Composable
private fun OfferedIceServers(runtime: OrchestratorRuntime) {
    val colors = yapColors
    val accounts by runtime.identity.accounts.collectAsState()
    BasicText(
        stringResource(Res.string.settings_offered_ice_servers).uppercase(),
        style = yapType.headingXs.copy(color = colors.textMuted),
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
    val offers = accounts.flatMap { account ->
        account.devices.filter { it.offeredIceServerUrls.isNotEmpty() }.map { account to it }
    }
    if (offers.isEmpty()) {
        BasicText(
            stringResource(Res.string.settings_no_offered_ice_servers),
            style = yapType.bodySm.copy(color = colors.textMuted),
        )
    }
    offers.forEach { (account, device) ->
        LabelValueRow(
            stringResource(Res.string.settings_offered_ice_server_by, account.displayName, DeviceNames.from(device.deviceId)),
            device.offeredIceServerUrls.joinToString(" "),
            selectable = true,
        )
    }
}
