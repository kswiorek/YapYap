package org.yapyap.media

/** A size and frame rate a camera lists. */
internal data class CameraMode(val width: Int, val height: Int, val frameRate: Int)

/**
 * The mode to open a camera listing [supported] in: its largest no bigger than [format]'s size, at the highest frame rate
 * up to [format]'s. With none that fits it is the [wantedCameraMode], for the platform to find the nearest.
 */
internal fun cameraMode(supported: List<CameraMode>, format: VideoFormat): CameraMode {
    val wanted = wantedCameraMode(format)
    return supported
        .filter { it.width <= wanted.width && it.height <= wanted.height && it.frameRate <= wanted.frameRate }
        .maxWithOrNull(compareBy<CameraMode> { it.width * it.height }.thenBy { it.frameRate })
        ?: wanted
}

/** What [format] asks of a camera: [VideoFormat.CAMERA_720P]'s size or frame rate where it names none. */
internal fun wantedCameraMode(format: VideoFormat): CameraMode {
    val size = checkNotNull(format.maxSize ?: VideoFormat.CAMERA_720P.maxSize)
    return CameraMode(size.width, size.height, checkNotNull(format.frameRate ?: VideoFormat.CAMERA_720P.frameRate))
}
