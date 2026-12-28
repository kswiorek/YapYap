package org.yapyap.gui.media

import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap

/** Turns one view's frames into pictures Compose draws, reusing its buffers from frame to frame. One thread at a time. */
internal interface VideoPixels {
    /** What a picture is drawn through to come out in its own colours; null for as it is. */
    val filter: ColorFilter?

    /** The picture of [width] by [height] pixels that [read] writes as packed BGRA; good until the one after the next. */
    fun picture(width: Int, height: Int, read: (ByteArray) -> Unit): ImageBitmap
}

/** The platform's [VideoPixels] for one view. */
internal expect fun videoPixels(): VideoPixels
