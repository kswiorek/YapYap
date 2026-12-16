package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.FolderOpen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapChip
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.state.SpaceRoomTree
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.space_category_move_confirm
import yapyap.composeapp.generated.resources.space_category_move_title
import yapyap.composeapp.generated.resources.space_category_new_hint
import yapyap.composeapp.generated.resources.space_category_none
import yapyap.composeapp.generated.resources.space_category_rename
import yapyap.composeapp.generated.resources.space_category_rename_hint

private val DIALOG_MAX_WIDTH = 420.dp

/**
 * Picks the category a room moves to: one of the space's [categories], none, or a name typed in. A typed name wins over
 * a picked chip. [onMove] gets the category, null for none. While [busy] the confirm button and Enter are disabled.
 */
@Composable
fun MoveToCategoryDialog(
    categories: List<String>,
    current: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onMove: (String?) -> Unit,
) {
    var picked by remember { mutableStateOf(current) }
    var typed by remember { mutableStateOf("") }
    val category = SpaceRoomTree.normalised(typed) ?: picked
    YapFormDialog(
        title = stringResource(Res.string.space_category_move_title),
        maxContentWidth = DIALOG_MAX_WIDTH,
        confirmLabel = stringResource(Res.string.space_category_move_confirm),
        confirmIcon = FontAwesomeIcons.Solid.FolderOpen,
        confirmEnabled = !busy,
        onConfirm = { if (!busy) onMove(category) },
        onDismiss = onDismiss,
    ) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            YapChip(
                stringResource(Res.string.space_category_none),
                selected = typed.isBlank() && picked == null,
                onClick = {
                    picked = null
                    typed = ""
                },
            )
            categories.forEach { name ->
                YapChip(
                    name,
                    selected = typed.isBlank() && picked == name,
                    onClick = {
                        picked = name
                        typed = ""
                    },
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        YapTextField(typed, { typed = it }, placeholder = stringResource(Res.string.space_category_new_hint))
    }
}

/** Renames a category; a blank name removes it from its rooms. While [busy] the confirm button and Enter are disabled. */
@Composable
fun RenameCategoryDialog(
    current: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var name by remember { mutableStateOf(current) }
    val canRename = !busy && SpaceRoomTree.normalised(name) != current
    YapFormDialog(
        title = stringResource(Res.string.space_category_rename),
        maxContentWidth = DIALOG_MAX_WIDTH,
        confirmLabel = stringResource(Res.string.common_save),
        confirmIcon = FontAwesomeIcons.Solid.Check,
        confirmEnabled = canRename,
        onConfirm = { if (canRename) onRename(name) },
        onDismiss = onDismiss,
    ) {
        YapTextField(name, { name = it }, placeholder = stringResource(Res.string.space_category_rename_hint))
    }
}
