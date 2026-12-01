package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter

/** Coil on iOS draws the first frame only; the iOS GUI is a stub. */
@Composable
actual fun WebImage(
    url: String,
    contentDescription: String?,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier,
) {
    AsyncImage(
        model = url,
        contentDescription = contentDescription,
        imageLoader = LocalYapImageLoader.current,
        contentScale = contentScale,
        onState = { if (it is AsyncImagePainter.State.Error) onError() },
        modifier = modifier,
    )
}
