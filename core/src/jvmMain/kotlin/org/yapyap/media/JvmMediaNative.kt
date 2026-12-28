package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.Device
import dev.onvoid.webrtc.media.DeviceChangeListener
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.MediaStreamTrack
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioDeviceModuleBase
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import dev.onvoid.webrtc.media.audio.VoiceActivityConfig
import dev.onvoid.webrtc.media.audio.VoiceActivityListener
import dev.onvoid.webrtc.media.video.VideoBufferConverter
import dev.onvoid.webrtc.media.video.VideoCaptureCapability
import dev.onvoid.webrtc.media.video.VideoContentHint
import dev.onvoid.webrtc.media.video.VideoDesktopSource
import dev.onvoid.webrtc.media.video.VideoDevice
import dev.onvoid.webrtc.media.video.VideoDeviceSource
import dev.onvoid.webrtc.media.video.VideoFrameBuffer
import dev.onvoid.webrtc.media.video.VideoTrackSink
import dev.onvoid.webrtc.media.video.codec.HardwareVideoEncoderFactory
import dev.onvoid.webrtc.media.video.desktop.DesktopCapturer
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.envelopes.SourceKind
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import dev.onvoid.webrtc.media.audio.AudioOptions as NativeAudioOptions

/**
 * The desktop media stack: Ktor's JVM engine on a webrtc-java [factory] this object owns, built around
 * [audioModule], and the devices webrtc-java lists. Local tracks are built on [factory] (docs/modules/av/design.md §8.1).
 * The audio module captures and plays out for every connection, so remote audio plays by itself and echo
 * cancellation sees both directions; libwebrtc starts recording and playout when the first stream needs them.
 * Cameras, screens and windows are opened per track, each on its own source; screens run a [GlibMainLoop] for the
 * Wayland portal. Closing this closes the engine, then disposes the factory and the audio module, then stops the loop.
 */
internal class JvmMediaNative(
    private val audioModule: AudioDeviceModuleBase,
    private val config: MediaConfig,
) : MediaNative {
    // Hardware encoders where the GPU has them, software where it does not (docs/modules/av/design.md §9).
    private val videoEncoders = HardwareVideoEncoderFactory()

    // Audio processing keeps running while every microphone sender is muted (libwebrtc skips it otherwise): the voice
    // gate mutes the microphone between words, and the voice detector and the input level need the audio to hear the
    // next one.
    internal val factory: PeerConnectionFactory = PeerConnectionFactory.builder()
        .setFieldTrials(mapOf("WebRTC-MutedStateKillSwitch" to "Enabled"))
        .setAudioDeviceModule(audioModule)
        .setVideoEncoderFactory(videoEncoders)
        .build()

    // Desktop sound for screen shares; null where this OS has none.
    private val desktopAudio = DesktopAudioCapture.forThisPlatform(config)

    // A pushed audio source walks its sinks unguarded while it pushes; senders change them. One at a time: a
    // sender change waits (suspending) for a push to end, a push during a sender change is skipped (10 ms).

    // Started with the first screen or window opened: only screen capture needs it (Wayland's portal).
    private val glibLoop = GlibMainLoop(config.loopQuitRetry)

    override val engine: WebRtcEngine = JvmWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoEngineTracks
    }

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        trySend(listDevices())
        val listener = object : DeviceChangeListener {
            override fun deviceConnected(device: Device) {
                trySend(listDevices())
            }

            override fun deviceDisconnected(device: Device) {
                trySend(listDevices())
            }
        }
        MediaDevices.addDeviceChangeListener(listener)
        awaitClose { MediaDevices.removeDeviceChangeListener(listener) }
    }.flowOn(Dispatchers.IO)

    override suspend fun openMic(options: AudioOptions): WebRtcMedia.AudioTrack = withContext(Dispatchers.IO) {
        val source = factory.createAudioSource(
            NativeAudioOptions().apply {
                echoCancellation = options.echoCancellation
                noiseSuppression = options.noiseSuppression
                autoGainControl = options.autoGainControl
                highpassFilter = true
            }
        )
        val track = factory.createAudioTrack(SourceKind.MIC.trackId, source)
        JvmAudioTrack(track, onDispose = { release(track) })
    }

    override fun screens(): List<MediaDevice> =
        desktopSources(ScreenCapturer(), MediaDeviceKind.SCREEN) + desktopSources(WindowCapturer(), MediaDeviceKind.WINDOW)

    /**
     * [capturer]'s sources as [kind] devices, the capturer freed after. On Wayland the PipeWire capturer lists one
     * placeholder without a title: the portal dialog picks what it shares when it starts.
     */
    private fun desktopSources(capturer: DesktopCapturer, kind: MediaDeviceKind): List<MediaDevice> =
        try {
            val picker = systemPickerAvailable()
            capturer.desktopSources.map { source ->
                MediaDevice(
                    id = MediaDeviceId("${kind.name.lowercase()}:${source.id}"),
                    kind = kind,
                    label = source.title.orEmpty(),
                    systemPicker = isSystemPickerSource(source.title, picker),
                )
            }
        } finally {
            capturer.dispose()
        }

    override suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        onEnded: () -> Unit,
    ): WebRtcMedia.VideoTrack =
        withContext(Dispatchers.IO) {
            when (device.value.substringBefore(':')) {
                "camera" -> openCamera(device, format)
                "screen", "window" -> openScreen(device, format)
                else -> throw MediaDeviceGoneException(device)
            }
        }

    override fun hardwareVideoCodecs(): Set<VideoCodec> =
        videoEncoders.hardwareCodecs.mapNotNull { info ->
            VideoCodec.entries.firstOrNull { it.name.equals(info.name, ignoreCase = true) }
        }.toSet()

    private fun openCamera(device: MediaDeviceId, format: VideoFormat): WebRtcMedia.VideoTrack {
        val camera = MediaDevices.getVideoCaptureDevices().firstOrNull { it.toMediaDevice(MediaDeviceKind.CAMERA).id == device }
            ?: throw MediaDeviceGoneException(device)
        val source = VideoDeviceSource()
        try {
            source.setVideoCaptureDevice(camera)
            source.setVideoCaptureCapability(captureFormat(camera, format))
            source.start()
            val track = factory.createVideoTrack(SourceKind.CAMERA.trackId, source)
                .apply { setContentHint(VideoContentHint.MOTION) }
            return JvmVideoTrack(track, onDispose = {
                release(track)
                source.stop()
                source.dispose()
            })
        } catch (e: Exception) {
            source.dispose()
            throw e
        }
    }

    /**
     * A screen or window still listed; on Wayland, starting it opens the portal dialog. The Wayland placeholder gets
     * a new id with every listing, so a picked placeholder opens as the one listed now.
     */
    private fun openScreen(device: MediaDeviceId, format: VideoFormat): WebRtcMedia.VideoTrack {
        val kind = if (device.value.startsWith("window:")) MediaDeviceKind.WINDOW else MediaDeviceKind.SCREEN
        val current = screens().filter { it.kind == kind }
        val listed = current.firstOrNull { it.id == device }
            ?: current.singleOrNull()?.takeIf { it.systemPicker }
            ?: throw MediaDeviceGoneException(device)
        glibLoop.start()
        // The portal's dialog opens with start(); its answer says whether the user picked anything.
        val portal = if (listed.systemPicker) PortalResponses() else null
        try {
            val source = VideoDesktopSource()
            val opened = try {
                source.setSourceId(listed.id.value.substringAfter(':').toLong(), kind == MediaDeviceKind.WINDOW)
                source.setFrameRate(format.frameRate)
                format.maxSize?.let { source.setMaxFrameSize(it.width, it.height) }
                source.start()
                val track = factory.createVideoTrack(SourceKind.SCREEN.trackId, source)
                    .apply { setContentHint(VideoContentHint.DETAIL) }
                JvmVideoTrack(track, onDispose = {
                    release(track)
                    source.stop()
                    source.dispose()
                })
            } catch (e: Exception) {
                source.dispose()
                throw e
            }
            if (portal != null && !awaitPick(opened, portal)) {
                opened.close()
                throw ScreenPickCancelledException()
            }
            return opened
        } finally {
            portal?.close()
        }
    }

    /**
     * Waits until the user answered the portal's dialog: picked (its answer, or a first frame, whichever comes
     * first) or dismissed it; a dialog left open for [MediaConfig.pickerTimeout] counts as dismissed. Blocks the media
     * queue meanwhile, as the dialog is modal for the share anyway. The track is new and ours alone, so its sink
     * changes here race nothing.
     */
    private fun awaitPick(track: JvmVideoTrack, portal: PortalResponses): Boolean {
        val native = track.getNative()
        val firstFrame = VideoTrackSink { frame ->
            frame.release()
            portal.picked.complete(true)
        }
        native.addSink(firstFrame)
        try {
            return portal.picked.get(config.pickerTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return false
        } finally {
            native.removeSink(firstFrame)
        }
    }

    /**
     * The camera's largest format no bigger than [format]'s size, at the highest frame rate up to [format]'s; the size
     * itself when the camera lists none that fits (libwebrtc then picks the nearest). A camera without a size asked
     * for is captured at 720p.
     */
    private fun captureFormat(camera: VideoDevice, format: VideoFormat): VideoCaptureCapability {
        val size = format.maxSize ?: VideoSize(1280, 720)
        return MediaDevices.getVideoCaptureCapabilities(camera)
            .filter { it.width <= size.width && it.height <= size.height && it.frameRate <= format.frameRate }
            .maxWithOrNull(compareBy<VideoCaptureCapability> { it.width * it.height }.thenBy { it.frameRate })
            ?: VideoCaptureCapability(size.width, size.height, format.frameRate)
    }

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        val chosen = audioDevice(device, MediaDeviceKind.MIC, MediaDevices.getAudioCaptureDevices())
            ?: MediaDevices.getDefaultAudioCaptureDevice() ?: return
        // The module switches only while stopped; a running capture restarts, on the old device if the switch failed.
        if (active) audioModule.stopRecording()
        try {
            audioModule.setRecordingDevice(chosen)
        } finally {
            if (active) {
                audioModule.initRecording()
                audioModule.startRecording()
            }
        }
    }

    override fun audioApps(): List<AudioApp> = desktopAudio?.apps(ProcessHandle.current()).orEmpty()

    override fun openDesktopAudio(target: DesktopAudio): WebRtcMedia.AudioTrack {
        val capture = desktopAudio
            ?: throw UnsupportedOperationException("No desktop sound capture on ${System.getProperty("os.name")}")
        val source = CustomAudioSource()
        val track = factory.createAudioTrack(SourceKind.SCREEN_AUDIO.trackId, source)
        val running = try {
            // The source guards its sinks itself, so senders may take or drop the track while it pushes.
            capture.start(target, ProcessHandle.current()) { block ->
                source.pushAudio(block, 16, SAMPLE_RATE, CHANNELS, BLOCK_FRAMES)
            }
        } catch (e: Exception) {
            release(track)
            source.dispose()
            throw e
        } catch (e: Error) {
            release(track)
            source.dispose()
            throw e
        }
        return JvmAudioTrack(track, onDispose = {
            running.close()
            release(track)
            source.dispose()
        })
    }

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit {
        val native = track.getNative()
        // Each frame holds a reference to its buffer, the capturer's own for a shared one, until released: one kept
        // starves a capturer with a fixed pool after its first frame.
        val sink = VideoTrackSink { frame ->
            try {
                frames(JvmVideoFrame(frame.buffer, frame.rotation))
            } finally {
                frame.release()
            }
        }
        native.addSink(sink)
        return { native.removeSink(sink) }
    }

    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        val chosen = audioDevice(device, MediaDeviceKind.SPEAKER, MediaDevices.getAudioRenderDevices())
            ?: MediaDevices.getDefaultAudioRenderDevice() ?: return
        if (active) audioModule.stopPlayout()
        try {
            audioModule.setPlayoutDevice(chosen)
        } finally {
            if (active) {
                audioModule.initPlayout()
                audioModule.startPlayout()
            }
        }
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        track.getNative().setVolume(volume)
    }

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean> = callbackFlow {
        val listener = VoiceActivityListener { speaking -> trySend(speaking) }
        factory.addVoiceActivityListener(
            VoiceActivityConfig(threshold, java.time.Duration.ofMillis(hangover.inWholeMilliseconds)),
            listener,
        )
        awaitClose { factory.removeVoiceActivityListener(listener) }
    }.conflate().flowOn(Dispatchers.IO)

    /** The connected device behind [id] among [devices]; null for no [id]; throws when it is gone. */
    private fun audioDevice(id: MediaDeviceId?, kind: MediaDeviceKind, devices: List<AudioDevice>): AudioDevice? =
        id?.let { wanted ->
            devices.firstOrNull { it.toMediaDevice(kind).id == wanted }
                ?: throw IllegalArgumentException("No connected ${kind.name.lowercase()} $wanted")
        }

    override fun close() {
        engine.close()
        factory.dispose()
        audioModule.dispose()
        glibLoop.close()
    }

    /**
     * Drops our reference to a closed track, silencing it first. A connection's sender may still hold the native
     * track (pausing it happens asynchronously, in the router); webrtc-java then reports "Native object was not
     * deleted" after dropping our reference, and the track is freed when its last holder lets go. Disposing it
     * again would touch a dead handle, so the report is only logged.
     */
    private fun release(track: MediaStreamTrack) {
        track.isEnabled = false
        try {
            track.dispose()
        } catch (e: Error) {
            if (e::class != Error::class) throw e
            AppLog.debug(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_CLOSED,
                message = "Closed track still held by a sender; freed when it lets go",
                fields = mapOf("error" to e.message),
            )
        }
    }

    private fun listDevices(): List<MediaDevice> =
        MediaDevices.getAudioCaptureDevices().map { it.toMediaDevice(MediaDeviceKind.MIC) } +
                MediaDevices.getAudioRenderDevices().map { it.toMediaDevice(MediaDeviceKind.SPEAKER) } +
                MediaDevices.getVideoCaptureDevices().map { it.toMediaDevice(MediaDeviceKind.CAMERA) }

    /** Kind-prefixed: a microphone and a speaker of one sound card may share a descriptor. */
    private fun Device.toMediaDevice(kind: MediaDeviceKind) =
        MediaDevice(MediaDeviceId("${kind.name.lowercase()}:$descriptor"), kind, name)

    companion object {
        /**
         * The audio module for a node: the system's sound devices when it has a user to hear and speak, none
         * (a headless module that captures silence and plays nowhere) for a relay, so a relay never touches
         * an audio system.
         */
        fun audioModule(withSound: Boolean): AudioDeviceModuleBase =
            if (withSound) {
                AudioDeviceModule().apply {
                    MediaDevices.getDefaultAudioCaptureDevice()?.let { setRecordingDevice(it) }
                    MediaDevices.getDefaultAudioRenderDevice()?.let { setPlayoutDevice(it) }
                }
            } else {
                HeadlessAudioDeviceModule()
            }
    }
}

/**
 * A frame valid while libwebrtc's sink callback runs; converted only when asked. A phone's camera sends its pictures as
 * the sensor took them, with the [rotation] (clockwise, in degrees) that turns them upright; the frame is the upright one.
 */
private class JvmVideoFrame(private val buffer: VideoFrameBuffer, private val rotation: Int) : VideoFrame {
    private val sideways = rotation == 90 || rotation == 270
    override val width: Int get() = if (sideways) buffer.height else buffer.width
    override val height: Int get() = if (sideways) buffer.width else buffer.height

    // libyuv's ARGB is B, G, R, A in memory.
    override fun writeBgra(into: ByteArray) {
        if (rotation == 0) return VideoBufferConverter.convertFromI420(buffer, into, FourCC.ARGB)
        val taken = ByteArray(buffer.width * buffer.height * 4)
        VideoBufferConverter.convertFromI420(buffer, taken, FourCC.ARGB)
        rotateBgra(taken, buffer.width, buffer.height, rotation, into)
    }
}

/** Writes [pixels], [width] × [height] of 4 bytes each, turned clockwise by [rotation] degrees into [into]. */
internal fun rotateBgra(pixels: ByteArray, width: Int, height: Int, rotation: Int, into: ByteArray) {
    val from = ByteBuffer.wrap(pixels).asIntBuffer()
    val to = ByteBuffer.wrap(into).asIntBuffer()
    for (y in 0 until height) {
        for (x in 0 until width) {
            val at = when (rotation) {
                90 -> x * height + (height - 1 - y)
                180 -> (height - 1 - y) * width + (width - 1 - x)
                270 -> (width - 1 - x) * height + y
                else -> y * width + x
            }
            to.put(at, from.get(y * width + x))
        }
    }
}

/**
 * Whether a desktop source titled [title] is the portal picker's placeholder rather than a screen or window: where
 * the picker is in use ([pickerAvailable]), its one entry has no title, which webrtc-java hands over as null (0.16)
 * or empty (1.0, from libwebrtc's `std::string`). Elsewhere an untitled source is a real, nameless window.
 */
internal fun isSystemPickerSource(title: String?, pickerAvailable: Boolean): Boolean =
    pickerAvailable && title.isNullOrEmpty()

/** Whether libwebrtc captures the desktop through PipeWire and the portal picker: a Wayland session, as it decides. */
internal fun systemPickerAvailable(): Boolean =
    System.getenv("XDG_SESSION_TYPE").orEmpty().contains("wayland", ignoreCase = true) &&
            !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty()
