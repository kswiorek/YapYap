@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.media

import WebRTC.RTCDefaultVideoDecoderFactory
import WebRTC.RTCDefaultVideoEncoderFactory
import WebRTC.RTCInitializeSSL
import WebRTC.RTCMediaConstraints
import WebRTC.RTCPeerConnectionFactory
import WebRTC.RTCVideoCapturer
import WebRTC.RTCVideoSource
import WebRTCBridge.yapAttach
import WebRTCBridge.yapDetach
import WebRTCBridge.yapForward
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
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeIntLe
import kotlinx.io.writeShortLe
import kotlinx.io.writeString
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import platform.AVFAudio.AVAudioPlayer
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.authorizationStatusForMediaType
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import kotlin.time.Duration

/**
 * iOS's media stack: Ktor's iOS engine on a WebRTC factory this object owns, whose audio module records and plays out for
 * every connection with the phone's own echo canceller. libwebrtc starts recording and playout when the first stream
 * needs them; [IosCallAudio] keeps the audio session and the output. The microphone follows the output (a headset's own,
 * or the phone's), so no input is listed.
 *
 * An interrupted microphone (a phone call) records again by itself, so it is never reported as ended.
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
    private var tone: AVAudioPlayer? = null

    override val engine: WebRtcEngine =
        IosWebRtcEngine(IosWebRtcEngineConfig().apply { rtcFactory = factory }, NoEngineTracks)

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        trySend(listDevices())
        val observer = IosCallAudio.onRouteChange { trySend(listDevices()) }
        awaitClose { observer.close() }
    }.distinctUntilChanged()

    private fun listDevices(): List<MediaDevice> = IosCallAudio.outputs() + cameras()

    override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack {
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
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack =
        if (device == SCREEN) openScreen(format, content, still, ended) else openCamera(device, format, content)

    private suspend fun openCamera(
        device: MediaDeviceId,
        format: VideoFormat,
        content: VideoContent,
    ): WebRtcMedia.VideoTrack {
        val size = format.maxSize ?: MediaSize(1280, 720)
        val source = videoSource(content)
        source.adaptOutputFormatToWidth(size.width, size.height, format.frameRate)
        val stop = startCamera(device, size, format.frameRate, source)
        return IosVideoTrack(factory.videoTrackWithSource(source, trackId = SourceKind.CAMERA.trackId), onDispose = stop)
    }

    private fun openScreen(
        format: VideoFormat,
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack {
        val source = videoSource(content)
        val stop = broadcast.start(format, source, still, ended)
        return IosVideoTrack(factory.videoTrackWithSource(source, trackId = SourceKind.SCREEN.trackId), onDispose = stop)
    }

    // iOS's tracks take no content hint: a source is a screencast, encoded for detail, or it is not.
    private fun videoSource(content: VideoContent): RTCVideoSource =
        factory.videoSourceForScreenCast(content == VideoContent.DETAIL)

    /** The new source shrinks and thins out the frames to [limit] itself. */
    override fun limitedTrack(
        track: WebRtcMedia.VideoTrack,
        content: VideoContent,
        limit: VideoLimit,
    ): WebRtcMedia.VideoTrack {
        val from = track.getNative()
        val source = videoSource(content)
        val capturer = RTCVideoCapturer(delegate = source)
        var adaptedTo: MediaSize? = null
        val sink = yapVideoSink { frame, width, height ->
            val upright = MediaSize(width, height)
            if (upright != adaptedTo) {
                adaptedTo = upright
                // In the frames' own shape: the source cuts off what is outside the shape it is given.
                val size = fitted(upright, limit.maxSize)
                source.adaptOutputFormatToWidth(size.width, size.height, limit.maxFrameRate ?: VideoFormat.MAX_FRAME_RATE)
            }
            yapForward(frame, source, capturer)
        }
        yapAttach(sink, from)
        return IosVideoTrack(
            factory.videoTrackWithSource(source, trackId = track.id),
            onDispose = { yapDetach(sink, from) },
        )
    }

    // VideoToolbox, on every iPhone; what it cannot take on libwebrtc encodes in software.
    override fun hardwareVideoCodecs(): Set<VideoCodec> = setOf(VideoCodec.H264)

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack =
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

    override fun playTone(samples: ShortArray?) {
        tone?.stop()
        tone = samples?.let(::loopingPlayer)?.also { it.play() }
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        track.getNative().source.volume = volume
    }

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? = null

    override fun close() {
        playTone(null)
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

/** Plays [samples], one channel at [TONE_SAMPLE_RATE], over and over through the call's audio session once started. */
private fun loopingPlayer(samples: ShortArray): AVAudioPlayer {
    val wav = wavOf(samples)
    val data = wav.usePinned { NSData.dataWithBytes(it.addressOf(0), wav.size.convert()) }
    return AVAudioPlayer(data = data, error = null).apply { numberOfLoops = -1 }
}

/** [samples] as a WAV file: the RIFF header of 16-bit PCM, then the samples, little-endian. */
internal fun wavOf(samples: ShortArray): ByteArray {
    val dataBytes = samples.size * Short.SIZE_BYTES
    return Buffer().apply {
        writeString("RIFF")
        writeIntLe(36 + dataBytes)
        writeString("WAVEfmt ")
        writeIntLe(16)
        writeShortLe(1)
        writeShortLe(1)
        writeIntLe(TONE_SAMPLE_RATE)
        writeIntLe(TONE_SAMPLE_RATE * Short.SIZE_BYTES)
        writeShortLe(Short.SIZE_BYTES.toShort())
        writeShortLe(Short.SIZE_BITS.toShort())
        writeString("data")
        writeIntLe(dataBytes)
        samples.forEach { writeShortLe(it) }
    }.readByteArray()
}
