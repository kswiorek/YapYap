package org.yapyap.media

import kotlin.math.max
import kotlin.math.min
import org.yapyap.protocol.envelopes.MediaSize

/** [screen] shrunk to fit [most], which is given lying down, whichever way the screen is; even, as encoders want it. */
internal fun fitted(screen: MediaSize, most: MediaSize?): MediaSize {
    val scale = if (most == null) 1.0 else minOf(
        1.0,
        max(most.width, most.height).toDouble() / max(screen.width, screen.height),
        min(most.width, most.height).toDouble() / min(screen.width, screen.height),
    )
    fun even(side: Int) = ((side * scale).toInt() / 2 * 2).coerceAtLeast(2)
    return MediaSize(even(screen.width), even(screen.height))
}
