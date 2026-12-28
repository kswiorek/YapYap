package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.FloatingSurface
import org.yapyap.gui.components.YapContextMenu
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.onEnterConfirm
import org.yapyap.gui.components.onSecondaryPress
import org.yapyap.gui.components.popupProperties
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.components.yapTouchTarget
import org.yapyap.gui.platform.touchInput
import androidx.compose.ui.unit.IntOffset
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.parseHexColour
import org.yapyap.gui.theme.yapColors
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_folder_colour_default
import yapyap.composeapp.generated.resources.space_folder_colour_option
import yapyap.composeapp.generated.resources.space_folder_rename
import yapyap.composeapp.generated.resources.space_folder_rename_hint

private val SWATCH_SIZE = 20.dp
private val RENAME_FIELD_WIDTH = 220.dp

/**
 * A right-click target for [folder]: its [content] in a box that opens a popup with a colour from the role palette
 * and Rename; the renamed folder and the colour go to [onStyle] (name, colour). A blank name clears the folder's
 * name. Touch rails use their long press for reordering, so folder styling stays pointer-only.
 */
@Composable
fun FolderMenuHost(
    folder: SpaceRailEntry.Folder,
    onStyle: (name: String?, colour: String?) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var menuAt by remember { mutableStateOf<IntOffset?>(null) }
    var renaming by remember { mutableStateOf(false) }
    val touch = touchInput()
    Box(
        modifier.then(
            if (touch) {
                Modifier
            } else {
                Modifier.onSecondaryPress { position ->
                    menuAt = IntOffset(position.x.toInt(), position.y.toInt())
                    true
                }
            },
        ),
        content = content,
    )
    if (!touch) {
        menuAt?.let { at ->
            YapContextMenu(
                offset = at,
                items = listOfNotNull(
                    ContextMenuItem(
                        FontAwesomeIcons.Solid.Pen,
                        stringResource(Res.string.space_folder_rename),
                        onClick = { renaming = true },
                    ),
                    if (folder.colour == null) null else ContextMenuItem(
                        FontAwesomeIcons.Solid.Undo,
                        stringResource(Res.string.space_folder_colour_default),
                        onClick = { onStyle(folder.name, null) },
                    ),
                ),
                onDismiss = { menuAt = null },
                header = {
                    ColourSwatches(folder.colour) { colour ->
                        menuAt = null
                        onStyle(folder.name, colour)
                    }
                },
            )
        }
    }
    if (renaming) {
        RenameFolderPopup(
            current = folder.name.orEmpty(),
            onDismiss = { renaming = false },
            onRename = { name ->
                renaming = false
                onStyle(name, folder.colour)
            },
        )
    }
}

/** The role palette as round swatches ([selected] is ringed); touch uses two rows of 48 dp targets. */
@Composable
private fun ColourSwatches(selected: String?, onPick: (String) -> Unit) {
    val colors = yapColors
    val rows = if (touchInput()) SpaceRoles.PALETTE.chunked(5) else listOf(SpaceRoles.PALETTE)
    Column(Modifier.padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { hex ->
                    val colour = parseHexColour(hex) ?: return@forEach
                    val label = stringResource(Res.string.space_folder_colour_option, hex)
                    Box(
                        Modifier.yapTouchTarget()
                            .semantics { contentDescription = label }
                            .yapClickable(CircleShape, role = Role.Button) { onPick(hex) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(SWATCH_SIZE).clip(CircleShape).background(colour)
                                .then(if (hex == selected) Modifier.border(2.dp, colors.textStrong, CircleShape) else Modifier),
                        )
                    }
                }
            }
        }
    }
}

/** A small popup with a name field; Enter renames, Esc or a click outside cancels. */
@Composable
private fun RenameFolderPopup(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Popup(onDismissRequest = onDismiss, properties = popupProperties(focusable = true)) {
        FloatingSurface {
            YapTextField(
                name,
                { name = it.take(SpaceRail.MAX_FOLDER_NAME_CHARS) },
                Modifier.padding(8.dp).width(RENAME_FIELD_WIDTH).focusRequester(focus)
                    .onEnterConfirm { onRename(name) },
                placeholder = stringResource(Res.string.space_folder_rename_hint),
            )
        }
    }
}
