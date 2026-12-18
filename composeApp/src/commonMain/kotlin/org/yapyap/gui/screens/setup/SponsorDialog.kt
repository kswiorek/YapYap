package org.yapyap.gui.screens.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.UserPlus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.platform.QrScanResult
import org.yapyap.gui.platform.scanQr
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.protocol.DeviceType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.sponsor_bad_shape
import yapyap.composeapp.generated.resources.sponsor_body
import yapyap.composeapp.generated.resources.sponsor_button
import yapyap.composeapp.generated.resources.sponsor_device_android
import yapyap.composeapp.generated.resources.sponsor_device_apple
import yapyap.composeapp.generated.resources.sponsor_device_desktop
import yapyap.composeapp.generated.resources.sponsor_device_headless
import yapyap.composeapp.generated.resources.sponsor_grant_admin
import yapyap.composeapp.generated.resources.sponsor_hint
import yapyap.composeapp.generated.resources.sponsor_scan_denied
import yapyap.composeapp.generated.resources.sponsor_scan_failed
import yapyap.composeapp.generated.resources.sponsor_scan_qr
import yapyap.composeapp.generated.resources.sponsor_preview_device_body
import yapyap.composeapp.generated.resources.sponsor_preview_device_title
import yapyap.composeapp.generated.resources.sponsor_preview_new_body
import yapyap.composeapp.generated.resources.sponsor_preview_new_title
import yapyap.composeapp.generated.resources.sponsor_title
import yapyap.composeapp.generated.resources.sponsor_working
import yapyap.composeapp.generated.resources.toast_sponsor_added
import yapyap.composeapp.generated.resources.toast_sponsor_added_no_admin
import yapyap.composeapp.generated.resources.toast_sponsor_failed

/**
 * S3 scan-mode, paste variant (camera deferred to the mobile milestone): the sponsor pastes the
 * newcomer's base64 invite code into a masked one-line field, and it is checked at once. A code that checks out shows
 * what kind of newcomer it carries, the admin toggle (new accounts only; it is meaningless for extra
 * devices) and enables Sponsor.
 */
@Composable
fun SponsorDialog(
    runtime: OrchestratorRuntime,
    session: YapSession,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val controller = remember(runtime) { SponsorController(scope, runtime.onboarding) }
    val state by controller.state.collectAsState()
    val scanner = remember { scanQr() }
    var code by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    val addedMsg = stringResource(Res.string.toast_sponsor_added)
    val addedNoAdminMsg = stringResource(Res.string.toast_sponsor_added_no_admin)

    val working = state is SponsorUiState.Submitting
    val canSubmit = state is SponsorUiState.Checked

    fun submit() = controller.submit { grantAdmin, outcome ->
        val note = if (grantAdmin && !outcome.adminGranted) addedNoAdminMsg else addedMsg
        session.showToast(note, ToastKind.Success)
        onDismiss()
    }

    YapFormDialog(
        title = stringResource(Res.string.sponsor_title),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel =
            if (working) stringResource(Res.string.sponsor_working) else stringResource(Res.string.sponsor_button),
        confirmIcon = FontAwesomeIcons.Solid.UserPlus,
        confirmEnabled = canSubmit,
        onConfirm = ::submit,
        onDismiss = onDismiss,
        dismissEnabled = !working,
    ) {
        BasicText(stringResource(Res.string.sponsor_body), style = yapType.bodySm.copy(color = yapColors.textSubtle))
        YapTextField(
            value = code,
            onValueChange = {
                code = it
                controller.codeChanged(it)
            },
            placeholder = stringResource(Res.string.sponsor_hint),
            // The code is pasted, never read or typed: one masked line, and a wrong one is pasted again.
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.padding(top = 12.dp),
        )
        if (scanner != null) {
            YapButton(
                stringResource(Res.string.sponsor_scan_qr),
                onClick = {
                    if (scanning) return@YapButton
                    scanning = true
                    scope.launch {
                        try {
                            when (val result = scanner.scan()) {
                                is QrScanResult.Scanned -> {
                                    code = result.text
                                    controller.codeChanged(result.text)
                                }

                                QrScanResult.PermissionDenied -> session.showToast(
                                    getString(Res.string.sponsor_scan_denied),
                                    ToastKind.Error,
                                )

                                QrScanResult.Cancelled -> Unit
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            session.showToast(getString(Res.string.sponsor_scan_failed), ToastKind.Error)
                        } finally {
                            scanning = false
                        }
                    }
                },
                enabled = !scanning,
                loading = scanning,
                variant = YapButtonVariant.Secondary,
                modifier = Modifier.padding(top = 8.dp).then(
                    if (LocalWidthClass.current == WidthClass.Compact) Modifier.fillMaxWidth() else Modifier,
                ),
            )
        }
        when (val s = state) {
            is SponsorUiState.Idle -> SponsorErrorLine(s.error)
            SponsorUiState.Inspecting -> Unit
            is SponsorUiState.Checked -> {
                InvitePreview(s.invite, s.grantAdmin, controller::setGrantAdmin)
                SponsorErrorLine(s.error)
            }

            is SponsorUiState.Submitting -> InvitePreview(s.invite, s.grantAdmin, controller::setGrantAdmin)
        }
    }
}

/** What the pasted code carries; the admin toggle shows only for new accounts. */
@Composable
private fun InvitePreview(invite: SponsorInvite, grantAdmin: Boolean, onGrantAdminChange: (Boolean) -> Unit) {
    when (invite) {
        is SponsorInvite.NewAccount -> PreviewCard(
            title = stringResource(Res.string.sponsor_preview_new_title),
            body = stringResource(Res.string.sponsor_preview_new_body, invite.displayName),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                YapSwitch(
                    checked = grantAdmin,
                    onCheckedChange = onGrantAdminChange,
                    label = stringResource(Res.string.sponsor_grant_admin),
                )
                BasicText(
                    stringResource(Res.string.sponsor_grant_admin),
                    style = yapType.bodySm.copy(color = yapColors.textDefault),
                    modifier = Modifier.padding(start = 10.dp),
                )
            }
        }

        is SponsorInvite.AddDevice -> PreviewCard(
            title = stringResource(Res.string.sponsor_preview_device_title),
            body = stringResource(Res.string.sponsor_preview_device_body, deviceTypeLabel(invite.deviceType)),
        )
    }
}

@Composable
private fun deviceTypeLabel(type: DeviceType): String = when (type) {
    DeviceType.APPLE -> stringResource(Res.string.sponsor_device_apple)
    DeviceType.ANDROID -> stringResource(Res.string.sponsor_device_android)
    DeviceType.DESKTOP -> stringResource(Res.string.sponsor_device_desktop)
    DeviceType.HEADLESS -> stringResource(Res.string.sponsor_device_headless)
}

@Composable
private fun SponsorErrorLine(error: SponsorError?) {
    when (error) {
        null -> Unit
        SponsorError.BadShape -> InlineError(stringResource(Res.string.sponsor_bad_shape))
        is SponsorError.Refused -> InlineError(error.text)
        is SponsorError.Failed -> InlineError(error.detail ?: stringResource(Res.string.toast_sponsor_failed))
    }
}

/** Invite preview card: title + one honest line + optional extra content. */
@Composable
private fun PreviewCard(
    title: String,
    body: String,
    extra: @Composable () -> Unit = {},
) {
    val colors = yapColors
    Column(
        Modifier.fillMaxWidth().padding(top = 12.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgApp)
            .padding(12.dp),
    ) {
        BasicText(title, style = yapType.bodySmMedium.copy(color = colors.textStrong))
        BasicText(
            body,
            style = yapType.bodySm.copy(color = colors.textSubtle),
            modifier = Modifier.padding(top = 4.dp),
        )
        extra()
    }
}
