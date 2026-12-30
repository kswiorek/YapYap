package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.AvailableUpdate
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.session.UpdateMethod
import org.yapyap.gui.state.UpdateNotice
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.update_available
import yapyap.composeapp.generated.resources.update_available_package
import yapyap.composeapp.generated.resources.update_dismiss
import yapyap.composeapp.generated.resources.update_download
import yapyap.composeapp.generated.resources.update_downloading
import yapyap.composeapp.generated.resources.update_install
import yapyap.composeapp.generated.resources.update_installing
import yapyap.composeapp.generated.resources.update_release_page
import yapyap.composeapp.generated.resources.update_restart
import yapyap.composeapp.generated.resources.update_restart_ready

/** Says that a new version is out, or installed and waiting for a restart, with the one thing to do about it. */
@Composable
fun UpdateBanner(
    notice: UpdateNotice,
    onInstall: (AvailableUpdate) -> Unit,
    onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (notice) {
        is UpdateNotice.Available -> {
            val update = notice.update
            when (notice.method) {
                UpdateMethod.NONE -> Unit

                UpdateMethod.PACKAGE_MANAGER -> UpdateRow(
                    stringResource(Res.string.update_available_package, update.version),
                    stringResource(Res.string.update_release_page),
                    onAction = { openUrl(update.releaseUrl) },
                    onDismiss = onDismiss,
                )

                UpdateMethod.INSTALLER, UpdateMethod.PACKAGE_MANAGER_PROMPT -> UpdateRow(
                    stringResource(Res.string.update_available, update.version),
                    stringResource(Res.string.update_install),
                    onAction = { onInstall(update) },
                    onDismiss = onDismiss,
                )

                UpdateMethod.DOWNLOAD -> UpdateRow(
                    stringResource(Res.string.update_available, update.version),
                    stringResource(Res.string.update_download),
                    onAction = { openUrl(update.asset.url) },
                    onDismiss = onDismiss,
                )

                UpdateMethod.RELEASE_PAGE -> UpdateRow(
                    stringResource(Res.string.update_available, update.version),
                    stringResource(Res.string.update_release_page),
                    onAction = { openUrl(update.releaseUrl) },
                    onDismiss = onDismiss,
                )
            }
        }

        is UpdateNotice.Downloading -> UpdateRow(
            stringResource(Res.string.update_downloading, notice.version, notice.percent),
            action = null,
            onAction = {},
            onDismiss = null,
        )

        is UpdateNotice.Installing -> UpdateRow(
            stringResource(Res.string.update_installing, notice.version),
            action = null,
            onAction = {},
            onDismiss = null,
        )

        is UpdateNotice.RestartReady -> UpdateRow(
            stringResource(Res.string.update_restart_ready, notice.version),
            stringResource(Res.string.update_restart),
            onAction = onRestart,
            onDismiss = onDismiss,
        )
    }
}

@Composable
private fun UpdateRow(text: String, action: String?, onAction: () -> Unit, onDismiss: (() -> Unit)?) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().background(colors.bgSurfaceHigh).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(text, style = yapType.bodySm.copy(color = colors.textDefault), modifier = Modifier.weight(1f))
        if (action != null) YapButton(action, onAction, compact = true)
        if (onDismiss != null) {
            YapIconButton(
                icon = FontAwesomeIcons.Solid.Times,
                contentDescription = stringResource(Res.string.update_dismiss),
                onClick = onDismiss,
                size = 12.dp,
                padding = 6.dp,
            )
        }
    }
}
