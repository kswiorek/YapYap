@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCCVPixelBuffer
import WebRTC.RTCCameraVideoCapturer
import WebRTC.RTCVideoCapturerDelegateProtocol
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CompletableDeferred
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceFormat
import platform.AVFoundation.AVCaptureDevicePositionFront
import platform.AVFoundation.AVFrameRateRange
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.position
import platform.AVFoundation.requestAccessForMediaType
import platform.CoreMedia.CMFormatDescriptionGetMediaSubType
import platform.CoreMedia.CMVideoFormatDescriptionGetDimensions
import platform.Foundation.NSNumber

/** The phone's cameras, the front one first, since a call turns that one on unless another was chosen. */
internal fun cameras(): List<MediaDevice> = captureDevices().map { camera ->
    MediaDevice(cameraId(camera), MediaDeviceKind.CAMERA, camera.localizedName)
}

/**
 * Starts [device] sending its pictures to [frames], which the caller keeps: the capturer holds it weakly. Asks the user
 * for the camera the first time. The format is the smallest that covers [size]; the returned call stops the capture.
 */
internal suspend fun startCamera(
    device: MediaDeviceId,
    size: VideoSize,
    frameRate: Int,
    frames: RTCVideoCapturerDelegateProtocol,
): () -> Unit {
    check(cameraAllowed()) { "No permission to use the camera" }
    val camera = captureDevices().firstOrNull { cameraId(it) == device } ?: throw MediaDeviceGoneException(device)
    val readable = RTCCVPixelBuffer.supportedPixelFormats().mapNotNull { (it as? NSNumber)?.unsignedIntValue }.toSet()
    val formats = RTCCameraVideoCapturer.supportedFormatsForDevice(camera).filterIsInstance<AVCaptureDeviceFormat>()
        .filter { CMFormatDescriptionGetMediaSubType(it.formatDescription) in readable }
    val format = formats
        .filter { with(sizeOf(it)) { width >= size.width && height >= size.height } }
        .minByOrNull { with(sizeOf(it)) { width * height } }
        ?: formats.maxByOrNull { with(sizeOf(it)) { width * height } }
        ?: error("The camera has no usable format")
    val fastest = format.videoSupportedFrameRateRanges.filterIsInstance<AVFrameRateRange>().maxOf { it.maxFrameRate }

    val capturer = RTCCameraVideoCapturer(delegate = frames)
    val started = CompletableDeferred<String?>()
    capturer.startCaptureWithDevice(camera, format, minOf(frameRate, fastest.toInt()).toLong()) { error ->
        started.complete(error?.localizedDescription)
    }
    val failure = started.await()
    check(failure == null) { "The camera did not start: $failure" }
    return { capturer.stopCapture() }
}

private fun captureDevices(): List<AVCaptureDevice> =
    RTCCameraVideoCapturer.captureDevices().filterIsInstance<AVCaptureDevice>()
        .sortedByDescending { it.position == AVCaptureDevicePositionFront }

private fun cameraId(camera: AVCaptureDevice) = MediaDeviceId("camera:${camera.uniqueID}")

private fun sizeOf(format: AVCaptureDeviceFormat): VideoSize =
    CMVideoFormatDescriptionGetDimensions(format.formatDescription).useContents { VideoSize(width, height) }

private suspend fun cameraAllowed(): Boolean = when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
    AVAuthorizationStatusAuthorized -> true
    AVAuthorizationStatusNotDetermined -> {
        val answer = CompletableDeferred<Boolean>()
        AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { answer.complete(it) }
        answer.await()
    }

    else -> false
}
