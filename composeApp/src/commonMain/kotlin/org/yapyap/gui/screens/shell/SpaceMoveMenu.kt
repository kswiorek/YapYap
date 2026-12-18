package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_role_move_down
import yapyap.composeapp.generated.resources.space_role_move_up

/** The Move up / Move down entries shared by room, space and folder menus; [enabled] disables them during a write. */
@Composable
internal fun moveUpDownItems(
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    enabled: Boolean = true,
): List<ContextMenuItem> = buildList {
    onMoveUp?.let {
        add(
            ContextMenuItem(
                FontAwesomeIcons.Solid.ChevronUp,
                stringResource(Res.string.space_role_move_up),
                enabled = enabled,
                onClick = it,
            ),
        )
    }
    onMoveDown?.let {
        add(
            ContextMenuItem(
                FontAwesomeIcons.Solid.ChevronDown,
                stringResource(Res.string.space_role_move_down),
                enabled = enabled,
                onClick = it,
            ),
        )
    }
}
