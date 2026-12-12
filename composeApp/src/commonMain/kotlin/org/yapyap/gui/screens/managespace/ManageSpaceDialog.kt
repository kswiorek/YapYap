package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.manage_space_description_hint
import yapyap.composeapp.generated.resources.manage_space_name_hint
import yapyap.composeapp.generated.resources.manage_space_title

private val DIALOG_MAX_WIDTH = 420.dp
private val DESCRIPTION_HEIGHT = 96.dp

/** Edits a space's name and description. While [saving] is set the save button and Enter are disabled. */
@Composable
fun ManageSpaceDialog(
    initialName: String,
    initialDescription: String,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, description: String) -> Unit,
) {
    val colors = yapColors
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    val canSave = name.isNotBlank() && !saving
    fun save() {
        if (canSave) onSave(name.trim(), description.trim())
    }
    ScrimOverlay(
        onDismiss = onDismiss,
        maxContentWidth = DIALOG_MAX_WIDTH,
        onConfirm = ::save,
        confirmEnabled = canSave,
    ) {
        YapDialogCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(Res.string.manage_space_title),
                    style = yapType.headingXl.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f),
                )
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onDismiss,
                    size = 16.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                )
            }
            Spacer(Modifier.height(12.dp))
            YapTextField(name, { name = it }, placeholder = stringResource(Res.string.manage_space_name_hint))
            Spacer(Modifier.height(8.dp))
            YapTextField(
                description,
                { description = it },
                modifier = Modifier.height(DESCRIPTION_HEIGHT),
                placeholder = stringResource(Res.string.manage_space_description_hint),
                singleLine = false,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onClick = onDismiss,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Times,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.common_save),
                    onClick = ::save,
                    enabled = canSave,
                    icon = FontAwesomeIcons.Solid.Check,
                )
            }
        }
    }
}
