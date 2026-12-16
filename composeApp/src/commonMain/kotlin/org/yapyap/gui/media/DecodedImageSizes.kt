package org.yapyap.gui.media

import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import org.yapyap.orchestrator.runtime.message.MediaSize

/**
 * Pixel sizes of images as decoded, kept per process and keyed by what each image is drawn from (a file
 * source, a URL). A list row scrolled back in is composed afresh: an image with no known size would fill
 * its whole box until it decoded again, then shrink under the scroll. Only touched from composition and
 * image callbacks, which run on the UI thread.
 */
private val sizes = mutableStateMapOf<Any, MediaSize>()

private const val DECODED_SIZE_CACHE_SIZE = 256

/** The size [key]'s image decoded to, or null until it has been drawn once. */
fun decodedImageSize(key: Any): MediaSize? = sizes[key]

/** Records [key]'s image as decoded at [size] pixels; an empty size is not kept. */
fun keepDecodedImageSize(key: Any, size: Size) {
    if (size.width < 1f || size.height < 1f) return
    sizes.remove(key)
    sizes[key] = MediaSize(size.width.toInt(), size.height.toInt())
    while (sizes.size > DECODED_SIZE_CACHE_SIZE) sizes.remove(sizes.keys.first())
}

/**
 * Reserves the box an image of [size] pixels takes once drawn: its natural size at this density, scaled
 * down, never up, to the incoming limits with its aspect kept. No size leaves the modifier as it is.
 */
@Composable
fun Modifier.reserveImageBox(size: MediaSize?): Modifier {
    if (size == null) return this
    val density = LocalDensity.current.density
    return widthIn(max = (size.width / density).dp)
        .heightIn(max = (size.height / density).dp)
        .aspectRatio(size.width.toFloat() / size.height)
}
