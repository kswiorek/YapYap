package org.yapyap.gui.screens.reset

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.Redo
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.TrashAlt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.failure_reset
import yapyap.composeapp.generated.resources.failure_retry
import yapyap.composeapp.generated.resources.failure_title
import yapyap.composeapp.generated.resources.failure_toggle_hide
import yapyap.composeapp.generated.resources.failure_toggle_show

/** Longest stack trace shown, so a deep trace cannot flood the screen. */
private const val MAX_TRACE_CHARS = 4000

@Composable
fun FailureScreen(session: YapSession, cause: Throwable) {
    val colors = yapColors
    var showDetails by remember { mutableStateOf(false) }
    StatusScreen(
        icon = FontAwesomeIcons.Solid.Times,
        iconTint = colors.danger,
        title = stringResource(Res.string.failure_title),
    ) {
        BasicText(
            cause.message ?: cause.toString(),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
        Spacer(Modifier.height(8.dp))
        YapButton(
            if (showDetails) stringResource(Res.string.failure_toggle_hide) else stringResource(Res.string.failure_toggle_show),
            onClick = { showDetails = !showDetails },
            variant = YapButtonVariant.Secondary,
            icon = if (showDetails) FontAwesomeIcons.Solid.ChevronUp else FontAwesomeIcons.Solid.ChevronDown,
        )
        if (showDetails) {
            SelectionContainer(Modifier.padding(top = 8.dp)) {
                BasicText(
                    cause.stackTraceToString().take(MAX_TRACE_CHARS),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        YapButton(
            stringResource(Res.string.failure_retry),
            onClick = { session.start() },
            modifier = Modifier.fillMaxWidth(),
            icon = FontAwesomeIcons.Solid.Redo,
        )
        Spacer(Modifier.height(8.dp))
        YapButton(
            stringResource(Res.string.failure_reset),
            onClick = { session.resetAndReboot() },
            variant = YapButtonVariant.Danger,
            modifier = Modifier.fillMaxWidth(),
            icon = FontAwesomeIcons.Solid.TrashAlt,
        )
    }
}
