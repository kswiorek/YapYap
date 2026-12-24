package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import org.yapyap.orchestrator.file.FileSource

/** Coil on iOS draws the first frame only; the iOS GUI is a stub (docs/modules/gui/11-files-and-embeds.md §1). */
@Composable
actual fun AnimatedImage(
    source: FileSource,
    contentDescription: String,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier,
) {
    AsyncImage(
        model = source,
        contentDescription = contentDescription,
        imageLoader = LocalYapImageLoader.current,
        contentScale = contentScale,
        onState = { state ->
            when (state) {
                is AsyncImagePainter.State.Error -> onError()
                is AsyncImagePainter.State.Success -> keepDecodedImageSize(source, state.painter.intrinsicSize)
                is AsyncImagePainter.State.Empty,
                is AsyncImagePainter.State.Loading -> Unit
            }
        },
        modifier = modifier,
    )
}
