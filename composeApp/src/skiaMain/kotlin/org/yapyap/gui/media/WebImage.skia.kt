package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okio.BufferedSource
import org.yapyap.gui.session.runGuarded

/**
 * Coil draws the first frame only here. Once it has the image in its disk cache, the cached bytes'
 * signature says whether the image may animate; if so, Skia plays it from that same cache entry.
 * No second download, and an image already cached animates as well.
 */
@Composable
actual fun WebImage(
    url: String,
    contentDescription: String?,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier,
) {
    val loader = LocalYapImageLoader.current
    val scope = rememberCoroutineScope()
    var animated by remember(url) { mutableStateOf(false) }
    val reserved = modifier.reserveImageBox(decodedImageSize(url))
    if (animated) {
        SkiaAnimation(url, { readCached(loader, url) { it.readByteArray() } }, contentDescription, contentScale, onError, reserved)
        return
    }
    AsyncImage(
        model = url,
        contentDescription = contentDescription,
        imageLoader = loader,
        contentScale = contentScale,
        onState = { state ->
            when (state) {
                is AsyncImagePainter.State.Error -> onError()
                is AsyncImagePainter.State.Success -> {
                    keepDecodedImageSize(url, state.painter.intrinsicSize)
                    scope.launch {
                        animated = runGuarded { withContext(Dispatchers.IO) { cachedMayAnimate(loader, url) } }
                            .getOrDefault(false)
                    }
                }

                else -> Unit
            }
        },
        modifier = reserved,
    )
}

private fun cachedMayAnimate(loader: ImageLoader, url: String): Boolean =
    readCached(loader, url) { image ->
        image.request(ANIMATED_SIGNATURE_BYTES.toLong())
        isAnimatedSignature(image.readByteArray(minOf(image.buffer.size, ANIMATED_SIGNATURE_BYTES.toLong())))
    } ?: false

/** What [read] makes of the bytes of [url] in the disk cache, or null when they are not there. */
private fun <T> readCached(loader: ImageLoader, url: String, read: (BufferedSource) -> T): T? =
    loader.diskCache?.let { cache ->
        cache.openSnapshot(url)?.use { snapshot -> cache.fileSystem.read(snapshot.data) { read(this) } }
    }
