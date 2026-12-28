package org.yapyap.gui.screens.reset

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Download
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.log_save
import yapyap.composeapp.generated.resources.settings_log_desc

/** Saves the log from a screen shown when the settings, which offer it too, cannot be opened. */
@Composable
internal fun SaveLogButton(session: YapSession) {
    YapButton(
        stringResource(Res.string.log_save),
        onClick = { session.saveLog() },
        variant = YapButtonVariant.Secondary,
        modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
        icon = FontAwesomeIcons.Solid.Download,
    )
    BasicText(
        stringResource(Res.string.settings_log_desc),
        style = yapType.bodyXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
    )
}
