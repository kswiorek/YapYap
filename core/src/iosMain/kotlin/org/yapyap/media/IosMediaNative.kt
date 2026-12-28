@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCDefaultVideoDecoderFactory
import WebRTC.RTCDefaultVideoEncoderFactory
import WebRTC.RTCInitializeSSL
import WebRTC.RTCMediaConstraints
import WebRTC.RTCPeerConnectionFactory
import WebRTCBridge.yapAttach
import WebRTCBridge.yapDetach
import WebRTCBridge.yapVideoSink
import WebRTCBridge.yapWriteBgra
import io.ktor.client.webrtc.IosWebRtcEngine
import io.ktor.client.webrtc.IosWebRtcEngineConfig
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.media.IosAudioTrack
import io.ktor.client.webrtc.media.IosVideoTrack
import io.ktor.client.webrtc.media.getNative
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import org.yapyap.protocol.envelopes.SourceKind
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.authorizationStatusForMediaType
import kotlin.time.Duration

/**
 * iOS's media stack: Ktor's iOS engine on a WebRTC factory this object owns, whose audio module records and plays out for
 * every connection with the phone's own echo canceller. libwebrtc starts recording and playout when the first stream
 * needs them; [IosCallAudio] keeps the audio session and the output. The microphone follows the output (a headset's own,
 * or the phone's), so no input is listed.
 *
 * The one screen to share is the whole phone's, which the system's own picker starts ([ScreenBroadcast]); iOS shares no
 * single window of another app, and its sound is not captured. The library has no voice detector for us, so
 * [voiceActivity] is null.
 */
internal class IosMediaNative(config: MediaConfig) : MediaNative {
    private val factory: RTCPeerConnectionFactory = run {
        RTCInitializeSSL()
        RTCPeerConnectionFactory(
            encoderFactory = RTCDefaultVideoEncoderFactory(),
            decoderFactory = RTCDefaultVideoDecoderFactory(),
        )
    }
    private val callAudio = IosCallAudio()
    private val broadcast = ScreenBroadcast(config)

    override val engine: WebRtcEngine =
        IosWebRtcEngine(IosWebRtcEngineConfig().apply { rtcFactory = factory }, NoEngineTracks)

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        trySend(listDevices())
        val observer = IosCallAudio.onRouteChange { trySend(listDevices()) }
        awaitClose { observer.close() }
    }.distinctUntilChanged()

    private fun listDevices(): List<MediaDevice> = IosCallAudio.outputs() + cameras()

    override suspend fun openMic(options: AudioOptions): WebRtcMedia.AudioTrack {
        check(AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeAudio) == AVAuthorizationStatusAuthorized) {
            "No permission to record audio"
        }
        val constraints = RTCMediaConstraints(
            mandatoryConstraints = mapOf<Any?, String>(
                "googEchoCancellation" to options.echoCancellation.toString(),
                "googNoiseSuppression" to options.noiseSuppression.toString(),
                "googAutoGainControl" to options.autoGainControl.toString(),
                "googHighpassFilter" to "true",
            ),
            optionalConstraints = null,
        )
        val source = factory.audioSourceWithConstraints(constraints)
        return IosAudioTrack(factory.audioTrackWithSource(source, trackId = SourceKind.MIC.trackId))
    }

    override fun screens(): List<MediaDevice> =
        if (broadcast.available) listOf(MediaDevice(SCREEN, MediaDeviceKind.SCREEN, "", systemPicker = true)) else emptyList()

    override suspend fun awaitPick(device: MediaDeviceId) {
        if (device == SCREEN) broadcast.pick()
    }

    override suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        onEnded: () -> Unit,
    ): WebRtcMedia.VideoTrack = if (device == SCREEN) openScreen(format, onEnded) else openCamera(device, format)

    private suspend fun openCamera(device: MediaDeviceId, format: VideoFormat): WebRtcMedia.VideoTrack {
        val size = format.maxSize ?: VideoSize(1280, 720)
        val source = factory.videoSource()
        source.adaptOutputFormatToWidth(size.width, size.height, format.frameRate)
        val stop = startCamera(device, size, format.frameRate, source)
        return IosVideoTrack(factory.videoTrackWithSource(source, trackId = SourceKind.CAMERA.trackId), onDispose = stop)
    }

    private fun openScreen(format: VideoFormat, onEnded: () -> Unit): WebRtcMedia.VideoTrack {
        val source = factory.videoSourceForScreenCast(true)
        val stop = broadcast.start(format, source, onEnded)
        return IosVideoTrack(factory.videoTrackWithSource(source, trackId = SourceKind.SCREEN.trackId), onDispose = stop)
    }

    // VideoToolbox, on every iPhone; what it cannot take on libwebrtc encodes in software.
    override fun hardwareVideoCodecs(): Set<VideoCodec> = setOf(VideoCodec.H264)

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio): WebRtcMedia.AudioTrack =
        throw UnsupportedOperationException("No desktop sound capture on iOS")

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit {
        val native = track.getNative()
        val sink = yapVideoSink { frame, width, height -> frame?.let { frames(IosVideoFrame(it, width, height)) } }
        yapAttach(sink, native)
        return { yapDetach(sink, native) }
    }

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected microphone $device: iOS's follows the output" }
    }

    /** [active] is unused: the output follows the audio session. */
    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) = callAudio.choose(device)

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        track.getNative().source.volume = volume
    }

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? = null

    override fun close() {
        broadcast.close()
        engine.close()
        callAudio.close()
    }

    private companion object {
        val SCREEN = MediaDeviceId("screen:phone")
    }
}

/** libwebrtc's [frame], upright; good only while its callback runs. */
private class IosVideoFrame(
    private val frame: COpaquePointer,
    override val width: Int,
    override val height: Int,
) : VideoFrame {
    override fun writeBgra(into: ByteArray) {
        require(into.size >= width * height * 4) { "The frame needs ${width * height * 4} bytes: ${into.size}" }
        into.usePinned { yapWriteBgra(frame, it.addressOf(0)) }
    }
}
