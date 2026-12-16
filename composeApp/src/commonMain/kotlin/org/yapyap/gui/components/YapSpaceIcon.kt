package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.state.rememberImageSource
import org.yapyap.gui.state.roomKey
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMediaKeys

/** [details]'s icon: its picture once that file is held on this device, otherwise its initials on a gradient. */
@Composable
fun YapSpaceIcon(
    details: SpaceDetails,
    size: Dp,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
) {
    YapSpaceIcon(
        roomKey(details.spaceId.roomId),
        details.name,
        size,
        modifier,
        shape,
        rememberImageSource(details.media[SpaceMediaKeys.ICON]),
    )
}

/** A space's icon: [image] (a local picture) when given, otherwise its initials on a gradient chosen by [key]. */
@Composable
fun YapSpaceIcon(
    key: String,
    name: String,
    size: Dp,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    image: FileSource? = null,
) {
    val (c1, c2) = remember(key) { gradientFor(key) }
    val initials = remember(name) { initialsOf(name) }
    Box(
        modifier.size(size).clip(shape).background(Brush.linearGradient(listOf(c1, c2))),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            initials,
            style = TextStyle(
                color = Color.White,
                fontSize = (size.value * 0.38f).sp,
                fontWeight = FontWeight.SemiBold
            ),
        )
        if (image != null) {
            AsyncImage(
                model = image,
                contentDescription = name,
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
