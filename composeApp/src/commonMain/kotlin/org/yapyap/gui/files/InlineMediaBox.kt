package org.yapyap.gui.files

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import org.yapyap.orchestrator.runtime.message.MediaSize
import kotlin.math.min

/**
 * The box an image of [size] pixels fills once loaded: its natural size at [density] pixels per dp,
 * scaled down, never up, to fit inside [maxWidth] x [maxHeight] with its aspect kept. Reserving it
 * before the image is decoded gives the row its final height from the first frame.
 */
fun reservedImageBox(size: MediaSize, density: Float, maxWidth: Dp, maxHeight: Dp): DpSize {
    val width = size.width / density
    val height = size.height / density
    val scale = min(1f, min(maxWidth.value / width, maxHeight.value / height))
    return DpSize((width * scale).dp, (height * scale).dp)
}

/** Width / height of [size], the shape a video box takes until its header is read. */
fun MediaSize.aspect(): Float = width.toFloat() / height
