package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter

/** Coil plays GIFs itself here: the loader carries its animated decoder ([addPlatformDecoders]). */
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
        onState = { state ->
            when (state) {
                is AsyncImagePainter.State.Error -> onError()
                is AsyncImagePainter.State.Success -> keepDecodedImageSize(url, state.painter.intrinsicSize)
                is AsyncImagePainter.State.Empty,
                is AsyncImagePainter.State.Loading -> Unit
            }
        },
        modifier = modifier.reserveImageBox(decodedImageSize(url)),
    )
}
