package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.BroadcastTower
import compose.icons.fontawesomeicons.solid.FileImport
import compose.icons.fontawesomeicons.solid.Key
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.platform.pickTextFile
import org.yapyap.gui.screens.shell.dateText
import org.yapyap.gui.screens.shell.dayOffset
import org.yapyap.gui.screens.shell.formatTime
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.push.LocalPushGatewayStatus
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.routing.router.PushGatewayFailure
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.push_gateway_change
import yapyap.composeapp.generated.resources.push_gateway_disable
import yapyap.composeapp.generated.resources.push_gateway_disable_desc
import yapyap.composeapp.generated.resources.push_gateway_failure_at
import yapyap.composeapp.generated.resources.push_gateway_failure_auth
import yapyap.composeapp.generated.resources.push_gateway_failure_day
import yapyap.composeapp.generated.resources.push_gateway_failure_none
import yapyap.composeapp.generated.resources.push_gateway_failure_quota
import yapyap.composeapp.generated.resources.push_gateway_failure_rejected
import yapyap.composeapp.generated.resources.push_gateway_failure_transient
import yapyap.composeapp.generated.resources.push_gateway_failure_unregistered
import yapyap.composeapp.generated.resources.push_gateway_fcm
import yapyap.composeapp.generated.resources.push_gateway_fcm_project
import yapyap.composeapp.generated.resources.push_gateway_fcm_setup_desc
import yapyap.composeapp.generated.resources.push_gateway_forwarded
import yapyap.composeapp.generated.resources.push_gateway_forwarded_desc
import yapyap.composeapp.generated.resources.push_gateway_intro
import yapyap.composeapp.generated.resources.push_gateway_last_failure
import yapyap.composeapp.generated.resources.push_gateway_set_up
import yapyap.composeapp.generated.resources.push_gateway_setup_api_key
import yapyap.composeapp.generated.resources.push_gateway_setup_app_id
import yapyap.composeapp.generated.resources.push_gateway_setup_choose_key
import yapyap.composeapp.generated.resources.push_gateway_setup_choose_key_title
import yapyap.composeapp.generated.resources.push_gateway_setup_confirm
import yapyap.composeapp.generated.resources.push_gateway_setup_fill
import yapyap.composeapp.generated.resources.push_gateway_setup_fill_title
import yapyap.composeapp.generated.resources.push_gateway_setup_help
import yapyap.composeapp.generated.resources.push_gateway_setup_json_filter
import yapyap.composeapp.generated.resources.push_gateway_setup_key
import yapyap.composeapp.generated.resources.push_gateway_setup_key_hint
import yapyap.composeapp.generated.resources.push_gateway_setup_key_malformed
import yapyap.composeapp.generated.resources.push_gateway_setup_key_note
import yapyap.composeapp.generated.resources.push_gateway_setup_key_of
import yapyap.composeapp.generated.resources.push_gateway_setup_key_other
import yapyap.composeapp.generated.resources.push_gateway_setup_project_id
import yapyap.composeapp.generated.resources.push_gateway_setup_public_note
import yapyap.composeapp.generated.resources.push_gateway_setup_sender_id
import yapyap.composeapp.generated.resources.push_gateway_setup_title
import yapyap.composeapp.generated.resources.push_gateway_setup_unreadable
import yapyap.composeapp.generated.resources.push_gateway_status
import yapyap.composeapp.generated.resources.push_gateway_status_active
import yapyap.composeapp.generated.resources.push_gateway_status_off
import yapyap.composeapp.generated.resources.push_gateway_status_waiting
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * Whether this device pushes through Firebase for the network's phones (docs/mobile/push-notifications.md §2), what it
 * forwarded, and its setup: [configured], the project's four identifiers, and a service account's key file, which stays
 * on this device. Forwarding UnifiedPush needs no setup; its toggle is one of the core's settings.
 */
@Composable
fun PushGatewaySection(
    configured: FcmClientConfig?,
    status: LocalPushGatewayStatus,
    timestamps24h: Boolean,
    busy: Boolean,
    editable: Boolean,
    controller: ServicesController,
) {
    BasicText(
        stringResource(Res.string.push_gateway_intro),
        style = yapType.bodySm.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(bottom = 4.dp),
    )
    if (configured == null) {
        SettingsRow(stringResource(Res.string.push_gateway_status), stringResource(Res.string.push_gateway_status_off)) {}
        if (editable) {
            SettingsRow(
                stringResource(Res.string.push_gateway_fcm),
                stringResource(Res.string.push_gateway_fcm_setup_desc),
            ) {
                YapButton(
                    stringResource(Res.string.push_gateway_set_up),
                    onClick = { controller.openGateway(null) },
                    compact = true,
                    enabled = !busy,
                    icon = FontAwesomeIcons.Solid.Key,
                )
            }
        }
        return
    }
    when (status) {
        // The file has it, and the network doesn't yet.
        LocalPushGatewayStatus.Disabled -> SettingsRow(
            stringResource(Res.string.push_gateway_status),
            stringResource(Res.string.push_gateway_status_waiting),
        ) {}

        is LocalPushGatewayStatus.Active -> GatewayActivity(status, timestamps24h)
    }
    SettingsRow(
        stringResource(Res.string.push_gateway_fcm),
        stringResource(Res.string.push_gateway_fcm_project, configured.projectId),
    ) {
        if (editable) {
            YapButton(
                stringResource(Res.string.push_gateway_change),
                onClick = { controller.openGateway(configured) },
                compact = true,
                variant = YapButtonVariant.Secondary,
                enabled = !busy,
                icon = FontAwesomeIcons.Solid.Key,
            )
        }
    }
    if (editable) {
        SettingsRow(
            stringResource(Res.string.push_gateway_disable),
            stringResource(Res.string.push_gateway_disable_desc),
        ) {
            YapButton(
                stringResource(Res.string.push_gateway_disable),
                onClick = { controller.askRemoval(HostedService.PushGateway) },
                compact = true,
                variant = YapButtonVariant.Danger,
                enabled = !busy,
            )
        }
    }
}

/** That the gateway runs, and what it forwarded since the node started. */
@Composable
private fun GatewayActivity(status: LocalPushGatewayStatus.Active, timestamps24h: Boolean) {
    SettingsRow(stringResource(Res.string.push_gateway_status), stringResource(Res.string.push_gateway_status_active)) {}
    SettingsRow(
        stringResource(Res.string.push_gateway_forwarded),
        stringResource(Res.string.push_gateway_forwarded_desc, status.wakesForwarded),
    ) {}
    val failure = status.lastFailure
    val failedAt = status.lastFailureAt
    SettingsRow(
        stringResource(Res.string.push_gateway_last_failure),
        if (failure == null || failedAt == null) {
            stringResource(Res.string.push_gateway_failure_none)
        } else {
            val time = formatTime(
                failedAt,
                timestamps24h,
                stringResource(Res.string.time_am),
                stringResource(Res.string.time_pm),
            )
            val at = if (dayOffset(failedAt) == 0) {
                time
            } else {
                stringResource(Res.string.push_gateway_failure_day, dateText(failedAt), time)
            }
            stringResource(Res.string.push_gateway_failure_at, failureText(failure), at)
        },
    ) {}
}

/** The Firebase setup: the four identifiers, filled in by hand or from `google-services.json`, and the key file. */
@Composable
fun GatewaySetupDialog(
    form: GatewayForm,
    busy: Boolean,
    controller: ServicesController,
    session: YapSession,
    scope: CoroutineScope,
) {
    val fillTitle = stringResource(Res.string.push_gateway_setup_fill_title)
    val keyTitle = stringResource(Res.string.push_gateway_setup_choose_key_title)
    val jsonFilter = stringResource(Res.string.push_gateway_setup_json_filter)
    fun pick(title: String, onPicked: (String) -> Unit) {
        scope.launch {
            runGuarded { pickTextFile(title, jsonFilter, listOf("json"), FirebaseFiles.MAX_FILE_BYTES) }
                .onSuccess { it?.let(onPicked) }
                .onFailure { session.showToast(it.message ?: getString(Res.string.toast_op_failed), ToastKind.Error) }
        }
    }
    YapFormDialog(
        title = stringResource(Res.string.push_gateway_setup_title),
        confirmLabel = stringResource(Res.string.push_gateway_setup_confirm),
        confirmIcon = FontAwesomeIcons.Solid.BroadcastTower,
        confirmEnabled = form.complete && !busy,
        onConfirm = controller::submitGateway,
        onDismiss = controller::closeForm,
        maxContentWidth = WIDE_DIALOG_WIDTH,
        maxHeight = SETUP_DIALOG_MAX_HEIGHT,
        dismissEnabled = !busy,
    ) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            FormNote(stringResource(Res.string.push_gateway_setup_help, FirebaseFiles.ANDROID_PACKAGE))
            Spacer(Modifier.height(8.dp))
            YapButton(
                stringResource(Res.string.push_gateway_setup_fill),
                onClick = { pick(fillTitle, controller::fillFromGoogleServices) },
                variant = YapButtonVariant.Secondary,
                enabled = !busy,
                icon = FontAwesomeIcons.Solid.FileImport,
            )
            if (form.googleServicesUnreadable) InlineError(stringResource(Res.string.push_gateway_setup_unreadable))
            FormField(stringResource(Res.string.push_gateway_setup_project_id), form.projectId, busy) { v ->
                controller.editGateway { it.copy(projectId = v) }
            }
            FormField(stringResource(Res.string.push_gateway_setup_app_id), form.applicationId, busy) { v ->
                controller.editGateway { it.copy(applicationId = v) }
            }
            FormField(stringResource(Res.string.push_gateway_setup_api_key), form.apiKey, busy) { v ->
                controller.editGateway { it.copy(apiKey = v) }
            }
            FormField(stringResource(Res.string.push_gateway_setup_sender_id), form.gcmSenderId, busy) { v ->
                controller.editGateway { it.copy(gcmSenderId = v) }
            }
            FormNote(stringResource(Res.string.push_gateway_setup_public_note))
            FormFieldLabel(stringResource(Res.string.push_gateway_setup_key))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The key file is a secret: masked, and one line, which JSON needs no newlines for.
                YapTextField(
                    form.serviceAccountJson,
                    { v -> controller.editGateway { it.copy(serviceAccountJson = v) } },
                    modifier = Modifier.weight(1f),
                    placeholder = stringResource(Res.string.push_gateway_setup_key_hint),
                    visualTransformation = PasswordVisualTransformation(),
                    isError = form.keyCheck == ServiceAccountCheck.Malformed,
                    enabled = !busy,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.push_gateway_setup_choose_key),
                    onClick = { pick(keyTitle) { json -> controller.editGateway { it.copy(serviceAccountJson = json) } } },
                    variant = YapButtonVariant.Secondary,
                    enabled = !busy,
                )
            }
            when (val key = form.keyCheck) {
                ServiceAccountCheck.Empty -> Unit
                ServiceAccountCheck.Malformed ->
                    InlineError(stringResource(Res.string.push_gateway_setup_key_malformed))

                is ServiceAccountCheck.Key -> {
                    val other = form.otherKeyProject
                    if (other != null) {
                        val named = form.projectId.trim()
                        FormNote(stringResource(Res.string.push_gateway_setup_key_other, other, named))
                    } else {
                        FormNote(stringResource(Res.string.push_gateway_setup_key_of, key.projectId))
                    }
                }
            }
            FormNote(stringResource(Res.string.push_gateway_setup_key_note))
            form.refusal?.let { InlineError(RefusalText.hostingText(it)) }
        }
    }
}

@Composable
private fun failureText(failure: PushGatewayFailure): String = stringResource(
    when (failure) {
        PushGatewayFailure.TOKEN_UNREGISTERED -> Res.string.push_gateway_failure_unregistered
        PushGatewayFailure.AUTH_FAILED -> Res.string.push_gateway_failure_auth
        PushGatewayFailure.QUOTA_EXCEEDED -> Res.string.push_gateway_failure_quota
        PushGatewayFailure.REJECTED -> Res.string.push_gateway_failure_rejected
        PushGatewayFailure.TRANSIENT_FAILURE -> Res.string.push_gateway_failure_transient
    },
)

/** The setup form's height on wider windows; it scrolls beyond, and fills the window on Compact. */
private val SETUP_DIALOG_MAX_HEIGHT = 640.dp
