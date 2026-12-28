package org.yapyap.media

import org.yapyap.protocol.envelopes.MediaSize

/** A size and frame rate a camera lists. */
internal data class CameraMode(val width: Int, val height: Int, val frameRate: Int)

/**
 * The mode to open a camera listing [supported] in: its largest no bigger than [format]'s size, at the highest frame rate
 * up to [format]'s. With none that fits it is what [format] asks for, for the platform to find the nearest. A camera
 * without a size asked for is captured at 720p.
 */
internal fun cameraMode(supported: List<CameraMode>, format: VideoFormat): CameraMode {
    val size = format.maxSize ?: MediaSize(1280, 720)
    return supported
        .filter { it.width <= size.width && it.height <= size.height && it.frameRate <= format.frameRate }
        .maxWithOrNull(compareBy<CameraMode> { it.width * it.height }.thenBy { it.frameRate })
        ?: CameraMode(size.width, size.height, format.frameRate)
}
