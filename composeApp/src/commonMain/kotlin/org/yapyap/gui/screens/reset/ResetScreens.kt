package org.yapyap.gui.screens.reset

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ExclamationTriangle
import compose.icons.fontawesomeicons.solid.TrashAlt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.CenterColumn
import org.yapyap.gui.components.PAGE_CONTENT_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.onEnterConfirm
import org.yapyap.gui.copy.ResetReasonText
import org.yapyap.gui.screens.settings.RESET_CONFIRM_TOKEN
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.ResetReason
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.reset_button
import yapyap.composeapp.generated.resources.reset_details
import yapyap.composeapp.generated.resources.reset_type_to_confirm

@Composable
fun ResetScreen(session: YapSession, reason: ResetReason, details: String) {
    val colors = yapColors
    var typed by remember { mutableStateOf("") }
    val canReset = typed == RESET_CONFIRM_TOKEN
    StatusScreen(
        icon = FontAwesomeIcons.Solid.ExclamationTriangle,
        iconTint = colors.warning,
        title = ResetReasonText.title(reason),
        modifier = Modifier.onEnterConfirm(enabled = canReset) { session.resetAndReboot() },
    ) {
        BasicText(
            ResetReasonText.body(reason),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
        if (details.isNotBlank()) {
            BasicText(
                stringResource(Res.string.reset_details, details),
                style = yapType.bodyXs.copy(color = colors.textMuted),
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        BasicText(
            ResetReasonText.nextStep(reason),
            style = yapType.bodySm.copy(color = colors.textMuted),
            modifier = Modifier.padding(top = 8.dp),
        )
        SaveLogButton(session)
        Spacer(Modifier.height(4.dp))
        YapTextField(typed, { typed = it }, placeholder = stringResource(Res.string.reset_type_to_confirm))
        Spacer(Modifier.height(12.dp))
        YapButton(
            stringResource(Res.string.reset_button),
            onClick = { session.resetAndReboot() },
            variant = YapButtonVariant.Danger,
            modifier = Modifier.fillMaxWidth(),
            enabled = canReset,
            icon = FontAwesomeIcons.Solid.TrashAlt,
        )
    }
}

/** Centred icon + title with screen-specific [content] below; shared by the reset and failure screens. */
@Composable
internal fun StatusScreen(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    CenterColumn {
        Column(
            modifier.widthIn(max = PAGE_CONTENT_WIDTH).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(32.dp), tint = iconTint)
            Spacer(Modifier.height(8.dp))
            BasicText(title, style = yapType.headingXl.copy(color = yapColors.textStrong))
            content()
        }
    }
}
