package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Bell
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.push.LocalPushTargetView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.push_alert_app
import yapyap.composeapp.generated.resources.push_alert_app_desc
import yapyap.composeapp.generated.resources.push_alert_change
import yapyap.composeapp.generated.resources.push_alert_form_address
import yapyap.composeapp.generated.resources.push_alert_form_confirm
import yapyap.composeapp.generated.resources.push_alert_form_help
import yapyap.composeapp.generated.resources.push_alert_form_malformed
import yapyap.composeapp.generated.resources.push_alert_form_note
import yapyap.composeapp.generated.resources.push_alert_form_title
import yapyap.composeapp.generated.resources.push_alert_notification_body
import yapyap.composeapp.generated.resources.push_alert_notification_title
import yapyap.composeapp.generated.resources.push_alert_off
import yapyap.composeapp.generated.resources.push_alert_on
import yapyap.composeapp.generated.resources.push_alert_set_up
import yapyap.composeapp.generated.resources.push_alert_toast_off
import yapyap.composeapp.generated.resources.push_alert_toast_on
import yapyap.composeapp.generated.resources.push_alert_turn_off
import yapyap.composeapp.generated.resources.push_alert_turn_off_desc
import yapyap.composeapp.generated.resources.push_wake_status

/**
 * The push rows of a platform whose system lets no push of ours wake YapYap: whether another app, Bark, tells the user
 * that messages wait, and its setup. The chain holds the address, so no preference repeats it.
 */
@Composable
fun AlertPushRows(session: YapSession, runtime: OrchestratorRuntime) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) {
        AlertPushController(scope, runtime.push) { notice -> scope.launch { toast(session, notice) } }
    }
    val state by controller.state.collectAsState()
    val target by runtime.push.localTarget.collectAsState()
    val host = (target as? LocalPushTargetView.UnifiedPush)?.endpointHost

    SettingsRow(
        stringResource(Res.string.push_wake_status),
        host?.let { stringResource(Res.string.push_alert_on, it) } ?: stringResource(Res.string.push_alert_off),
    ) {}
    SettingsRow(stringResource(Res.string.push_alert_app), stringResource(Res.string.push_alert_app_desc)) {
        YapButton(
            stringResource(if (host == null) Res.string.push_alert_set_up else Res.string.push_alert_change),
            onClick = controller::openForm,
            compact = true,
            variant = if (host == null) YapButtonVariant.Primary else YapButtonVariant.Secondary,
            enabled = !state.busy,
            icon = FontAwesomeIcons.Solid.Bell,
        )
    }
    if (host != null) {
        SettingsRow(
            stringResource(Res.string.push_alert_turn_off),
            stringResource(Res.string.push_alert_turn_off_desc),
        ) {
            YapButton(
                stringResource(Res.string.push_alert_turn_off),
                onClick = controller::turnOff,
                compact = true,
                variant = YapButtonVariant.Danger,
                enabled = !state.busy,
            )
        }
    }
    state.form?.let { form ->
        SettingsDialog { AlertPushDialog(form, state.busy, controller) }
    }
}

@Composable
private fun AlertPushDialog(form: AlertPushForm, busy: Boolean, controller: AlertPushController) {
    val title = stringResource(Res.string.push_alert_notification_title)
    val body = stringResource(Res.string.push_alert_notification_body)
    YapFormDialog(
        title = stringResource(Res.string.push_alert_form_title),
        confirmLabel = stringResource(Res.string.push_alert_form_confirm),
        confirmIcon = FontAwesomeIcons.Solid.Bell,
        confirmEnabled = form.parsed != null && !busy,
        onConfirm = { controller.submit(title, body) },
        onDismiss = controller::closeForm,
        maxContentWidth = WIDE_DIALOG_WIDTH,
        dismissEnabled = !busy,
    ) {
        FormNote(stringResource(Res.string.push_alert_form_help))
        FormField(stringResource(Res.string.push_alert_form_address), form.address, busy, onChange = controller::edit)
        if (form.malformed) InlineError(stringResource(Res.string.push_alert_form_malformed))
        FormNote(stringResource(Res.string.push_alert_form_note))
        form.refusal?.let { InlineError(RefusalText.alertTargetText(it)) }
    }
}

private suspend fun toast(session: YapSession, notice: AlertPushNotice) = when (notice) {
    AlertPushNotice.TurnedOn -> session.showToast(getString(Res.string.push_alert_toast_on), ToastKind.Success)
    AlertPushNotice.TurnedOff -> session.showToast(getString(Res.string.push_alert_toast_off), ToastKind.Success)
    is AlertPushNotice.Refused -> session.showToast(RefusalText.global(notice.reason), ToastKind.Error)
    is AlertPushNotice.Failed -> session.showToast(notice.message, ToastKind.Error)
}
