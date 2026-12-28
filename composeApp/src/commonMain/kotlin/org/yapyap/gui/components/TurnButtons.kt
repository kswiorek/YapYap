package org.yapyap.gui.components

import androidx.compose.runtime.Composable
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.RedoAlt
import compose.icons.fontawesomeicons.solid.UndoAlt
import org.jetbrains.compose.resources.stringResource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_turn_left
import yapyap.composeapp.generated.resources.desc_turn_right
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/** The two buttons that turn a picture by 90 degrees, each looking as [YapIconButton] draws it with the same parameters. */
@Composable
fun TurnButtons(
    onTurn: (clockwise: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    tint: Color = yapColors.iconDefault,
) {
    val turnLeft = stringResource(Res.string.desc_turn_left)
    val turnRight = stringResource(Res.string.desc_turn_right)
    YapIconButton(FontAwesomeIcons.Solid.UndoAlt, turnLeft, { onTurn(false) }, modifier, size, tint)
    YapIconButton(FontAwesomeIcons.Solid.RedoAlt, turnRight, { onTurn(true) }, modifier, size, tint)
}
