package org.yapyap.gui.state

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.media.CameraFacing
import org.yapyap.media.Media
import org.yapyap.media.MediaDevice
import org.yapyap.media.MediaDeviceKind
import org.yapyap.media.OpenResult
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.protocol.LocalSourceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_camera_failed
import yapyap.composeapp.generated.resources.call_camera_gone
import yapyap.composeapp.generated.resources.call_camera_none
import yapyap.composeapp.generated.resources.call_camera_not_allowed
import kotlin.time.Duration.Companion.seconds

/** A camera that is on, its [source] the opener's to close, and the phone's [other] one to change to, if it has any. */
data class OpenedCamera(val source: LocalSourceId, val device: MediaDevice, val other: MediaDevice?) {
    /** We see ourselves as in a mirror; a phone's back camera shows what others see. */
    val mirrored: Boolean get() = device.facing != CameraFacing.BACK
}

/**
 * Turns this device's camera on, for a call or a test: asks for leave to use it (the platform's `askCameraPermission`),
 * finds the camera and opens it, saying what went wrong through [onError].
 */
class CameraOpener(
    private val media: Media,
    private val askCamera: suspend () -> Boolean,
    private val onError: (String) -> Unit,
) {
    /** The [saved] camera while connected, else the first one; null when none could be opened. */
    suspend fun open(saved: String?, format: VideoFormat): OpenedCamera? {
        if (!askCamera()) return failed(getString(Res.string.call_camera_not_allowed))
        val cameras = cameras()
        val camera = cameras.firstOrNull { it.id.value == saved } ?: cameras.firstOrNull()
            ?: return failed(getString(Res.string.call_camera_none))
        return open(camera, format)
    }

    /** [camera], as one found before; null when it could not be opened. */
    suspend fun open(camera: MediaDevice, format: VideoFormat): OpenedCamera? =
        when (val result = runGuarded { media.open(camera.id, format, VideoContent.MOTION) }.getOrElse { OpenResult.Failed }) {
            is OpenResult.Opened -> OpenedCamera(result.source, camera, otherThan(camera))
            OpenResult.DeviceGone -> failed(getString(Res.string.call_camera_gone))
            OpenResult.Failed -> failed(getString(Res.string.call_camera_failed))
            // A camera has no system picker to dismiss.
            OpenResult.Cancelled -> null
        }

    private fun failed(message: String): OpenedCamera? {
        onError(message)
        return null
    }

    private suspend fun otherThan(camera: MediaDevice): MediaDevice? =
        if (camera.facing == null) null else cameras().firstOrNull { it.facing != null && it.facing != camera.facing }

    /** The connected cameras; waits a moment for the first listing when nobody has asked for the devices yet. */
    private suspend fun cameras(): List<MediaDevice> = media.devices.value
        .ifEmpty { withTimeoutOrNull(DEVICE_LISTING) { media.devices.first { it.isNotEmpty() } }.orEmpty() }
        .filter { it.kind == MediaDeviceKind.CAMERA }

    private companion object {
        val DEVICE_LISTING = 2.seconds
    }
}
