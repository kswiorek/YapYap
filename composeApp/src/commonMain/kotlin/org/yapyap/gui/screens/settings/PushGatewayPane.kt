package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.platform.pickTextFile
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.screens.shell.dateText
import org.yapyap.gui.screens.shell.dayOffset
import org.yapyap.gui.screens.shell.formatTime
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.push.LocalPushGatewayStatus
import org.yapyap.routing.router.PushGatewayFailure
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.push_gateway_change
import yapyap.composeapp.generated.resources.push_gateway_disable
import yapyap.composeapp.generated.resources.push_gateway_disable_body
import yapyap.composeapp.generated.resources.push_gateway_disable_desc
import yapyap.composeapp.generated.resources.push_gateway_disable_title
import yapyap.composeapp.generated.resources.push_gateway_drop_fcm
import yapyap.composeapp.generated.resources.push_gateway_drop_fcm_body
import yapyap.composeapp.generated.resources.push_gateway_drop_fcm_title
import yapyap.composeapp.generated.resources.push_gateway_failure_at
import yapyap.composeapp.generated.resources.push_gateway_failure_auth
import yapyap.composeapp.generated.resources.push_gateway_failure_day
import yapyap.composeapp.generated.resources.push_gateway_failure_none
import yapyap.composeapp.generated.resources.push_gateway_failure_quota
import yapyap.composeapp.generated.resources.push_gateway_failure_rejected
import yapyap.composeapp.generated.resources.push_gateway_failure_transient
import yapyap.composeapp.generated.resources.push_gateway_failure_unregistered
import yapyap.composeapp.generated.resources.push_gateway_fcm
import yapyap.composeapp.generated.resources.push_gateway_fcm_off_desc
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
import yapyap.composeapp.generated.resources.push_gateway_setup_key_mismatch
import yapyap.composeapp.generated.resources.push_gateway_setup_key_of
import yapyap.composeapp.generated.resources.push_gateway_setup_keyring_note
import yapyap.composeapp.generated.resources.push_gateway_setup_project_id
import yapyap.composeapp.generated.resources.push_gateway_setup_public_note
import yapyap.composeapp.generated.resources.push_gateway_setup_sender_id
import yapyap.composeapp.generated.resources.push_gateway_setup_title
import yapyap.composeapp.generated.resources.push_gateway_setup_unreadable
import yapyap.composeapp.generated.resources.push_gateway_status
import yapyap.composeapp.generated.resources.push_gateway_status_active
import yapyap.composeapp.generated.resources.push_gateway_status_off
import yapyap.composeapp.generated.resources.push_gateway_toast_configured
import yapyap.composeapp.generated.resources.push_gateway_toast_disabled
import yapyap.composeapp.generated.resources.push_gateway_toast_vapid_only
import yapyap.composeapp.generated.resources.push_gateway_turn_on
import yapyap.composeapp.generated.resources.push_gateway_vapid
import yapyap.composeapp.generated.resources.push_gateway_vapid_off
import yapyap.composeapp.generated.resources.push_gateway_vapid_on
import yapyap.composeapp.generated.resources.push_gateway_vapid_only
import yapyap.composeapp.generated.resources.push_gateway_vapid_only_desc
import yapyap.composeapp.generated.resources.settings_nav_push_gateway
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm
import yapyap.composeapp.generated.resources.toast_op_failed

/**
 * Settings → Push gateway (docs/mobile/push-notifications.md, P8): whether this device runs a push gateway for the
 * network's phones, what it forwarded, and the setup. Firebase needs the project's four identifiers and its service
 * account's key file, which goes into this device's keyring; WebPush needs nothing but the VAPID key the core makes.
 * Shown where `Capabilities.pushGateway` is set: the desktop.
 */
@Composable
fun PushGatewayPane(session: YapSession, runtime: OrchestratorRuntime) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) {
        PushGatewayController(scope, runtime.push) { notice -> scope.launch { toast(session, notice) } }
    }
    val state by controller.state.collectAsState()
    val status by runtime.push.localGatewayStatus.collectAsState()
    val gateways by runtime.push.gateways.collectAsState()
    val local by runtime.identity.localAccount.collectAsState()
    val prefs by session.prefsController.prefs.collectAsState()
    val readOnly = LocalReadOnly.current
    val colors = yapColors

    PaneTitle(stringResource(Res.string.settings_nav_push_gateway))
    BasicText(
        stringResource(Res.string.push_gateway_intro),
        style = yapType.bodySm.copy(color = colors.textMuted),
        modifier = Modifier.padding(bottom = 4.dp),
    )
    when (val active = status) {
        LocalPushGatewayStatus.Disabled -> {
            SettingsRow(
                stringResource(Res.string.push_gateway_status),
                stringResource(Res.string.push_gateway_status_off),
            ) {}
            if (!readOnly) {
                SettingsRow(
                    stringResource(Res.string.push_gateway_fcm),
                    stringResource(Res.string.push_gateway_fcm_setup_desc),
                ) {
                    YapButton(
                        stringResource(Res.string.push_gateway_set_up),
                        onClick = { controller.openSetup(null) },
                        compact = true,
                        enabled = !state.busy,
                        icon = FontAwesomeIcons.Solid.Key,
                    )
                }
                SettingsRow(
                    stringResource(Res.string.push_gateway_vapid_only),
                    stringResource(Res.string.push_gateway_vapid_only_desc),
                ) {
                    YapButton(
                        stringResource(Res.string.push_gateway_turn_on),
                        onClick = controller::enableVapidOnly,
                        compact = true,
                        variant = YapButtonVariant.Secondary,
                        loading = state.busy,
                        icon = FontAwesomeIcons.Solid.BroadcastTower,
                    )
                }
            }
        }

        is LocalPushGatewayStatus.Active -> {
            val localDevice = local?.devices?.firstOrNull { it.isLocal }?.deviceId
            val published = gateways.firstOrNull { it.deviceId == localDevice }?.fcm
            SettingsRow(
                stringResource(Res.string.push_gateway_status),
                stringResource(Res.string.push_gateway_status_active),
            ) {}
            SettingsRow(
                stringResource(Res.string.push_gateway_fcm),
                active.fcmProjectId?.let { stringResource(Res.string.push_gateway_fcm_project, it) }
                    ?: stringResource(Res.string.push_gateway_fcm_off_desc),
            ) {
                if (!readOnly) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        YapButton(
                            stringResource(
                                if (active.fcmProjectId == null) {
                                    Res.string.push_gateway_set_up
                                } else {
                                    Res.string.push_gateway_change
                                },
                            ),
                            onClick = { controller.openSetup(published) },
                            compact = true,
                            variant = YapButtonVariant.Secondary,
                            enabled = !state.busy,
                            icon = FontAwesomeIcons.Solid.Key,
                        )
                        if (active.fcmProjectId != null) {
                            YapButton(
                                stringResource(Res.string.push_gateway_drop_fcm),
                                onClick = { controller.ask(GatewayConfirm.DROP_FCM) },
                                compact = true,
                                variant = YapButtonVariant.Ghost,
                                enabled = !state.busy,
                            )
                        }
                    }
                }
            }
            SettingsRow(
                stringResource(Res.string.push_gateway_vapid),
                stringResource(
                    if (active.hasVapid) Res.string.push_gateway_vapid_on else Res.string.push_gateway_vapid_off,
                ),
            ) {}
            SettingsRow(
                stringResource(Res.string.push_gateway_forwarded),
                stringResource(Res.string.push_gateway_forwarded_desc, active.wakesForwarded),
            ) {}
            val failure = active.lastFailure
            val failedAt = active.lastFailureAt
            SettingsRow(
                stringResource(Res.string.push_gateway_last_failure),
                if (failure == null || failedAt == null) {
                    stringResource(Res.string.push_gateway_failure_none)
                } else {
                    val time = formatTime(
                        failedAt,
                        prefs.chat.timestamps24h,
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
            if (!readOnly) {
                SettingsRow(
                    stringResource(Res.string.push_gateway_disable),
                    stringResource(Res.string.push_gateway_disable_desc),
                ) {
                    YapButton(
                        stringResource(Res.string.push_gateway_disable),
                        onClick = { controller.ask(GatewayConfirm.DISABLE) },
                        compact = true,
                        variant = YapButtonVariant.Danger,
                        loading = state.busy,
                    )
                }
            }
        }
    }

    state.form?.let { form ->
        SettingsDialog { GatewaySetupDialog(form, state.busy, controller, session, scope) }
    }
    state.confirming?.let { confirming ->
        SettingsDialog {
            ConfirmDialog(
                title = stringResource(
                    when (confirming) {
                        GatewayConfirm.DROP_FCM -> Res.string.push_gateway_drop_fcm_title
                        GatewayConfirm.DISABLE -> Res.string.push_gateway_disable_title
                    },
                ),
                body = stringResource(
                    when (confirming) {
                        GatewayConfirm.DROP_FCM -> Res.string.push_gateway_drop_fcm_body
                        GatewayConfirm.DISABLE -> Res.string.push_gateway_disable_body
                    },
                ),
                confirmLabel = stringResource(
                    when (confirming) {
                        GatewayConfirm.DROP_FCM -> Res.string.push_gateway_drop_fcm
                        GatewayConfirm.DISABLE -> Res.string.push_gateway_disable
                    },
                ),
                onConfirm = controller::confirm,
                onCancel = controller::cancelConfirm,
            )
        }
    }
}

/** The Firebase setup: the four identifiers, filled in by hand or from `google-services.json`, and the key file. */
@Composable
private fun GatewaySetupDialog(
    form: GatewayForm,
    busy: Boolean,
    controller: PushGatewayController,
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
        onConfirm = controller::submit,
        onDismiss = controller::closeSetup,
        maxContentWidth = WIDE_DIALOG_WIDTH,
        maxHeight = SETUP_DIALOG_MAX_HEIGHT,
        dismissEnabled = !busy,
    ) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            Note(stringResource(Res.string.push_gateway_setup_help, FirebaseFiles.ANDROID_PACKAGE))
            Spacer(Modifier.height(8.dp))
            YapButton(
                stringResource(Res.string.push_gateway_setup_fill),
                onClick = { pick(fillTitle, controller::fillFromGoogleServices) },
                variant = YapButtonVariant.Secondary,
                enabled = !busy,
                icon = FontAwesomeIcons.Solid.FileImport,
            )
            if (form.googleServicesUnreadable) InlineError(stringResource(Res.string.push_gateway_setup_unreadable))
            Field(stringResource(Res.string.push_gateway_setup_project_id), form.projectId, busy) { v ->
                controller.edit { it.copy(projectId = v) }
            }
            Field(stringResource(Res.string.push_gateway_setup_app_id), form.applicationId, busy) { v ->
                controller.edit { it.copy(applicationId = v) }
            }
            Field(stringResource(Res.string.push_gateway_setup_api_key), form.apiKey, busy) { v ->
                controller.edit { it.copy(apiKey = v) }
            }
            Field(stringResource(Res.string.push_gateway_setup_sender_id), form.gcmSenderId, busy) { v ->
                controller.edit { it.copy(gcmSenderId = v) }
            }
            Note(stringResource(Res.string.push_gateway_setup_public_note))
            FieldLabel(stringResource(Res.string.push_gateway_setup_key))
            Row(verticalAlignment = Alignment.CenterVertically) {
                // The key file is a secret: masked, and one line, which JSON needs no newlines for.
                YapTextField(
                    form.serviceAccountJson,
                    { v -> controller.edit { it.copy(serviceAccountJson = v) } },
                    modifier = Modifier.weight(1f),
                    placeholder = stringResource(Res.string.push_gateway_setup_key_hint),
                    visualTransformation = PasswordVisualTransformation(),
                    isError = form.keyCheck == ServiceAccountCheck.Malformed || form.mismatchedKeyProject != null,
                    enabled = !busy,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.push_gateway_setup_choose_key),
                    onClick = { pick(keyTitle) { json -> controller.edit { it.copy(serviceAccountJson = json) } } },
                    variant = YapButtonVariant.Secondary,
                    enabled = !busy,
                )
            }
            when (val key = form.keyCheck) {
                ServiceAccountCheck.Empty -> Unit
                ServiceAccountCheck.Malformed ->
                    InlineError(stringResource(Res.string.push_gateway_setup_key_malformed))

                is ServiceAccountCheck.Key -> {
                    val other = form.mismatchedKeyProject
                    if (other != null) {
                        val named = form.projectId.trim()
                        InlineError(stringResource(Res.string.push_gateway_setup_key_mismatch, other, named))
                    } else {
                        Note(stringResource(Res.string.push_gateway_setup_key_of, key.projectId))
                    }
                }
            }
            Note(stringResource(Res.string.push_gateway_setup_keyring_note))
            form.refusal?.let { InlineError(RefusalText.pushGatewayText(it)) }
        }
    }
}

@Composable
private fun Field(label: String, value: String, busy: Boolean, onChange: (String) -> Unit) {
    FieldLabel(label)
    YapTextField(value, onChange, enabled = !busy)
}

@Composable
private fun FieldLabel(text: String) {
    BasicText(
        text,
        style = yapType.bodyXsMedium.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp),
    )
}

@Composable
private fun Note(text: String) {
    BasicText(
        text,
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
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

private suspend fun toast(session: YapSession, notice: GatewayNotice) {
    when (notice) {
        GatewayNotice.Configured ->
            session.showToast(getString(Res.string.push_gateway_toast_configured), ToastKind.Success)

        GatewayNotice.VapidOnly ->
            session.showToast(getString(Res.string.push_gateway_toast_vapid_only), ToastKind.Success)

        GatewayNotice.Disabled ->
            session.showToast(getString(Res.string.push_gateway_toast_disabled), ToastKind.Success)
        is GatewayNotice.ConfigRefused -> session.showToast(RefusalText.pushGateway(notice.reason), ToastKind.Error)
        is GatewayNotice.PublishRefused -> session.showToast(RefusalText.global(notice.reason), ToastKind.Error)
        is GatewayNotice.Failed -> session.showToast(
            notice.message ?: getString(Res.string.toast_op_failed),
            ToastKind.Error,
        )
    }
}

/** The setup form's height on wider windows; it scrolls beyond, and fills the window on Compact. */
private val SETUP_DIALOG_MAX_HEIGHT = 640.dp
