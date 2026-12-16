package org.yapyap.gui.screens.createspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_space_name_hint
import yapyap.composeapp.generated.resources.create_space_title

private val DIALOG_MAX_WIDTH = 420.dp

/** Names a new space. While [creating] is set the confirm button and Enter are disabled, so a double press cannot create two. */
@Composable
fun CreateSpaceDialog(
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (name: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    val canCreate = name.isNotBlank() && !creating
    fun create() {
        if (canCreate) onCreate(name.trim())
    }
    YapFormDialog(
        title = stringResource(Res.string.create_space_title),
        maxContentWidth = DIALOG_MAX_WIDTH,
        confirmLabel = stringResource(Res.string.common_create),
        confirmIcon = FontAwesomeIcons.Solid.Plus,
        confirmEnabled = canCreate,
        onConfirm = ::create,
        onDismiss = onDismiss,
    ) {
        YapTextField(name, { name = it }, placeholder = stringResource(Res.string.create_space_name_hint))
    }
}
