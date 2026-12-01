package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale

/**
 * An image from the web, through the shared loader and its disk cache. A GIF or animated WebP
 * plays, looping, with no controls, as in Discord. [onError] fires when it cannot be loaded.
 */
@Composable
expect fun WebImage(
    url: String,
    contentDescription: String?,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
)

/** How many leading bytes [isAnimatedSignature] looks at. */
const val ANIMATED_SIGNATURE_BYTES = 21

/**
 * Whether [header] opens a file that may animate: a GIF, or a WebP whose extended header sets the
 * animation flag. A still WebP, JPEG or PNG is not, so it is never read again to look for frames.
 */
fun isAnimatedSignature(header: ByteArray): Boolean {
    fun ascii(at: Int, text: String) =
        header.size >= at + text.length && text.indices.all { header[at + it] == text[it].code.toByte() }
    if (ascii(0, "GIF8")) return true
    return ascii(0, "RIFF") && ascii(8, "WEBP") && ascii(12, "VP8X") &&
            header.size > 20 && (header[20].toInt() and WEBP_ANIMATION_FLAG) != 0
}

private const val WEBP_ANIMATION_FLAG = 0x02
