package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.NetworkPolicyProblem
import org.yapyap.gui.screens.shell.dateText
import org.yapyap.gui.screens.shell.formatTime
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_network_policy
import yapyap.composeapp.generated.resources.settings_network_policy_fetch_failed
import yapyap.composeapp.generated.resources.settings_network_policy_in_use
import yapyap.composeapp.generated.resources.settings_network_policy_last_accepted
import yapyap.composeapp.generated.resources.settings_network_policy_malformed
import yapyap.composeapp.generated.resources.settings_network_policy_never
import yapyap.composeapp.generated.resources.settings_network_policy_no_schema
import yapyap.composeapp.generated.resources.settings_network_policy_problem
import yapyap.composeapp.generated.resources.settings_network_policy_rejected
import yapyap.composeapp.generated.resources.settings_network_policy_source
import yapyap.composeapp.generated.resources.settings_network_policy_source_description
import yapyap.composeapp.generated.resources.settings_network_policy_unknown
import yapyap.composeapp.generated.resources.settings_network_policy_unknown_schema
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm

/**
 * The network policy this device follows (docs/modules/updates.md §2.4): the file in use, when it last applied and why the
 * last try did not; admins also name the network's file here.
 */
@Composable
fun NetworkPolicySection(session: YapSession, runtime: OrchestratorRuntime) {
    val colors = yapColors
    val scope = rememberCoroutineScope()
    val status by runtime.config.networkPolicy.collectAsState()
    val isAdmin by runtime.admin.localIsAdmin.collectAsState()
    val networkUrl by runtime.admin.networkPolicyUrl.collectAsState()
    val prefs by session.prefsController.prefs.collectAsState()
    BasicText(
        stringResource(Res.string.settings_network_policy).uppercase(),
        style = yapType.headingXs.copy(color = colors.textMuted),
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
    LabelValueRow(
        stringResource(Res.string.settings_network_policy_in_use),
        status.url ?: stringResource(Res.string.settings_network_policy_unknown),
        selectable = status.url != null,
    )
    val accepted = status.lastAccepted
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    LabelValueRow(
        stringResource(Res.string.settings_network_policy_last_accepted),
        if (accepted == null) {
            stringResource(Res.string.settings_network_policy_never)
        } else {
            "${dateText(accepted)} ${formatTime(accepted, prefs.chat.timestamps24h, am, pm)}"
        },
    )
    status.problem?.let { problem ->
        LabelValueRow(stringResource(Res.string.settings_network_policy_problem), problemText(problem), selectable = true)
    }
    if (isAdmin) {
        EditableTextRow(
            title = stringResource(Res.string.settings_network_policy_source),
            description = stringResource(Res.string.settings_network_policy_source_description),
            initial = networkUrl,
            isSecret = false,
            onSave = { url -> scope.launchGlobalOp(session, null) { runtime.admin.setNetworkPolicyUrl(url) } },
            onReset = { scope.launchGlobalOp(session, null) { runtime.admin.setNetworkPolicyUrl("") } },
        )
    }
}

@Composable
private fun problemText(problem: NetworkPolicyProblem): String = when (problem) {
    is NetworkPolicyProblem.FetchFailed -> stringResource(Res.string.settings_network_policy_fetch_failed, problem.detail)
    is NetworkPolicyProblem.UnknownSchema -> problem.schema?.let {
        stringResource(Res.string.settings_network_policy_unknown_schema, it.toString())
    } ?: stringResource(Res.string.settings_network_policy_no_schema)
    is NetworkPolicyProblem.Malformed -> stringResource(Res.string.settings_network_policy_malformed, problem.detail)
    is NetworkPolicyProblem.Rejected ->
        stringResource(Res.string.settings_network_policy_rejected, problem.reasons.joinToString("; "))
}
