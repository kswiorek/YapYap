package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.yapColors

/** A dark disc behind a button that lies on a picture or video, so that it shows on a bright one too. */
@Composable
fun Modifier.pictureDisc(): Modifier = clip(CircleShape).background(yapColors.scrim)

/** A button on a picture or video, on its own [pictureDisc]. */
@Composable
fun PictureButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) =
    YapIconButton(icon, contentDescription, onClick, modifier.pictureDisc(), size = size, tint = Color.White)
