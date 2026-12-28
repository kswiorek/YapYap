package org.yapyap.media

/** A size and frame rate a camera lists. */
internal data class CameraMode(val width: Int, val height: Int, val frameRate: Int)

/**
 * The mode to open a camera listing [supported] in: its largest no bigger than [format]'s size, at the highest frame rate
 * up to [format]'s. With none that fits it is what [format] asks for, for the platform to find the nearest. A camera
 * without a size or a frame rate asked for is captured at [VideoFormat.CAMERA_720P]'s.
 */
internal fun cameraMode(supported: List<CameraMode>, format: VideoFormat): CameraMode {
    val size = format.maxSize ?: VideoSize(1280, 720)
    val frameRate = cameraFrameRate(format)
    return supported
        .filter { it.width <= size.width && it.height <= size.height && it.frameRate <= frameRate }
        .maxWithOrNull(compareBy<CameraMode> { it.width * it.height }.thenBy { it.frameRate })
        ?: CameraMode(size.width, size.height, frameRate)
}

/** The frame rate a camera is opened at for [format]. */
internal fun cameraFrameRate(format: VideoFormat): Int = format.frameRate ?: 30
