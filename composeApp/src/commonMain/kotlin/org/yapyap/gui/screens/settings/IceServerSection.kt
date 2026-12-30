package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Server
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.OutsideSearch
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.ice_server_address
import yapyap.composeapp.generated.resources.ice_server_change
import yapyap.composeapp.generated.resources.ice_server_intro
import yapyap.composeapp.generated.resources.ice_server_none
import yapyap.composeapp.generated.resources.ice_server_remove
import yapyap.composeapp.generated.resources.ice_server_remove_desc
import yapyap.composeapp.generated.resources.ice_server_set_up
import yapyap.composeapp.generated.resources.ice_server_setup_addresses
import yapyap.composeapp.generated.resources.ice_server_setup_addresses_note
import yapyap.composeapp.generated.resources.ice_server_setup_confirm
import yapyap.composeapp.generated.resources.ice_server_setup_credential
import yapyap.composeapp.generated.resources.ice_server_setup_public_note
import yapyap.composeapp.generated.resources.ice_server_setup_title
import yapyap.composeapp.generated.resources.ice_server_setup_username

/** The STUN or TURN server this device offers its network (docs/modules/headless/plan.md §9.2), and its setup. */
@Composable
fun IceServerSection(configured: HostedIceServer?, busy: Boolean, editable: Boolean, controller: ServicesController) {
    OutsideSearch {
        BasicText(
            stringResource(Res.string.ice_server_intro),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(bottom = 4.dp),
        )
    }
    SettingsRow(
        stringResource(Res.string.ice_server_address),
        configured?.urls?.joinToString(" ") ?: stringResource(Res.string.ice_server_none),
    ) {
        if (editable) {
            YapButton(
                stringResource(if (configured == null) Res.string.ice_server_set_up else Res.string.ice_server_change),
                onClick = { controller.openIceServer(configured) },
                compact = true,
                variant = if (configured == null) YapButtonVariant.Primary else YapButtonVariant.Secondary,
                enabled = !busy,
                icon = FontAwesomeIcons.Solid.Server,
            )
        }
    }
    if (editable && configured != null) {
        SettingsRow(
            stringResource(Res.string.ice_server_remove),
            stringResource(Res.string.ice_server_remove_desc),
        ) {
            YapButton(
                stringResource(Res.string.ice_server_remove),
                onClick = { controller.askRemoval(HostedService.IceServer) },
                compact = true,
                variant = YapButtonVariant.Danger,
                enabled = !busy,
            )
        }
    }
}

/** The server's addresses, and the username and password a TURN server needs. */
@Composable
fun IceServerDialog(form: IceServerForm, busy: Boolean, controller: ServicesController) {
    YapFormDialog(
        title = stringResource(Res.string.ice_server_setup_title),
        confirmLabel = stringResource(Res.string.ice_server_setup_confirm),
        confirmIcon = FontAwesomeIcons.Solid.Server,
        confirmEnabled = form.complete && !busy,
        onConfirm = controller::submitIceServer,
        onDismiss = controller::closeForm,
        maxContentWidth = WIDE_DIALOG_WIDTH,
        dismissEnabled = !busy,
    ) {
        FormField(stringResource(Res.string.ice_server_setup_addresses), form.addresses, busy) { v ->
            controller.editIceServer { it.copy(addresses = v) }
        }
        FormNote(stringResource(Res.string.ice_server_setup_addresses_note))
        FormField(stringResource(Res.string.ice_server_setup_username), form.username, busy) { v ->
            controller.editIceServer { it.copy(username = v) }
        }
        FormField(
            stringResource(Res.string.ice_server_setup_credential),
            form.credential,
            busy,
            visualTransformation = PasswordVisualTransformation(),
        ) { v -> controller.editIceServer { it.copy(credential = v) } }
        FormNote(stringResource(Res.string.ice_server_setup_public_note))
        form.refusal?.let { InlineError(RefusalText.hostingText(it)) }
    }
}
