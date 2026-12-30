package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.PeerConnectionObserver
import dev.onvoid.webrtc.RTCConfiguration
import dev.onvoid.webrtc.media.Device
import dev.onvoid.webrtc.media.DeviceChangeListener
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.MediaStreamTrack
import dev.onvoid.webrtc.media.MediaStreamTrackState
import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioDeviceModuleBase
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import dev.onvoid.webrtc.media.audio.VoiceActivityConfig
import dev.onvoid.webrtc.media.audio.VoiceActivityListener
import dev.onvoid.webrtc.media.video.VideoCaptureCapability
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.VideoContentHint
import dev.onvoid.webrtc.media.video.VideoDesktopSource
import dev.onvoid.webrtc.media.video.VideoDevice
import dev.onvoid.webrtc.media.video.VideoDeviceSource
import dev.onvoid.webrtc.media.video.VideoFrameAccess
import dev.onvoid.webrtc.media.video.VideoTrack
import dev.onvoid.webrtc.media.video.VideoTrackSink
import dev.onvoid.webrtc.media.video.codec.HardwareVideoEncoderFactory
import dev.onvoid.webrtc.media.video.desktop.DesktopCapturer
import dev.onvoid.webrtc.media.video.desktop.ScreenCapturer
import dev.onvoid.webrtc.media.video.desktop.WindowCapturer
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.config.DesktopOs
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import java.awt.GraphicsEnvironment
import java.awt.HeadlessException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.time.Duration
import dev.onvoid.webrtc.media.audio.AudioOptions as NativeAudioOptions
import dev.onvoid.webrtc.media.video.VideoFrame as NativeFrame
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * The desktop media stack: Ktor's JVM engine on a webrtc-java [factory] this object owns, built around
 * [audioModule], and the devices webrtc-java lists. Local tracks are built on [factory] (docs/modules/av/design.md §8.1).
 * The audio module captures and plays out for every connection, so remote audio plays by itself and echo
 * cancellation sees both directions; libwebrtc starts recording and playout when the first stream needs them.
 * Cameras, screens and windows are opened per track, each on its own source; screens run a [GlibMainLoop] for the
 * Wayland portal. Closing this closes the connections, then disposes the factory and the audio module, then stops the loop.
 */
internal class JvmMediaNative(
    internal val audioModule: AudioDeviceModuleBase,
    private val config: MediaConfig,
) : MediaNative {
    // Hardware encoders where the GPU has them, software where it does not (docs/modules/av/design.md §9.1).
    private val videoEncoders = HardwareVideoEncoderFactory()

    // Audio processing keeps running while every microphone sender is muted (libwebrtc skips it otherwise): the voice
    // gate mutes the microphone between words, and the voice detector and the input level need the audio to hear the
    // next one. Only the processing the factory builds itself sees this trial: an AudioProcessing of our own goes deaf
    // with the first mute.
    internal val factory: PeerConnectionFactory = PeerConnectionFactory.builder()
        .setFieldTrials(mapOf("WebRTC-MutedStateKillSwitch" to "Enabled"))
        .setAudioDeviceModule(audioModule)
        .setVideoEncoderFactory(videoEncoders)
        .build()

    // Never connects anywhere. libwebrtc shuts the audio module down with the last connection, after which every call
    // to it fails, and puts it back on the default devices with the next first one; this one keeps it running. Null for
    // the headless module, which has no devices.
    private val idleConnection =
        if (audioModule is HeadlessAudioDeviceModule) null
        else factory.createPeerConnection(RTCConfiguration(), PeerConnectionObserver { })

    init {
        // Only now: the connection has just put the module on libwebrtc's own defaults.
        if (audioModule !is HeadlessAudioDeviceModule) {
            MediaDevices.getDefaultAudioCaptureDevice()?.let { audioModule.setRecordingDevice(it) }
            MediaDevices.getDefaultAudioRenderDevice()?.let {
                audioModule.setPlayoutDevice(it)
                playingOn = it
            }
        }
    }

    // Desktop sound for screen shares; null where this OS has none.
    private val desktopAudio = DesktopAudioCapture.forThisPlatform(config)

    // Puts calls on the chosen devices where the audio module cannot; null where it can, and without sound devices.
    private val routing = if (audioModule is HeadlessAudioDeviceModule) null else PulseCallRouting.forThisPlatform()

    // The microphone chosen for calls, null for the system's default. Written on the media queue, like [openMics].
    private var chosenMicrophone: MediaDeviceId? = null
    private var openMics = 0

    // The microphone the audio module records from, once a call or a choice set it; the device listeners read it.
    @Volatile
    private var recordingFrom: AudioDevice? = null

    // The output last chosen for calls, null for the system's default, and the tone playing there. On the media queue.
    private var chosenSpeaker: MediaDeviceId? = null
    private var tone: LoopedTone? = null

    // The speaker the audio module plays on; null once it is gone, since the module goes on in silence and does not
    // find it again. The device listeners write it too.
    @Volatile
    private var playingOn: AudioDevice? = null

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

    override suspend fun openMic(
        options: AudioOptions,
        ended: () -> Unit,
    ): WebRtcMedia.AudioTrack = withContext(Dispatchers.IO) {
        // The headless module captures silence without a device.
        if (audioModule !is HeadlessAudioDeviceModule) followMicrophone()
        val source = factory.createAudioSource(
            NativeAudioOptions().apply {
                echoCancellation = options.echoCancellation
                noiseSuppression = options.noiseSuppression
                autoGainControl = options.autoGainControl
                highpassFilter = true
            }
        )
        val captured = factory.createAudioTrack(SourceKind.MIC.trackId, source)
        val gain = if (options.autoGainControl) releasingOnFailure({ release(captured) }) { MicrophoneGain(captured, config) } else null
        val track = if (gain == null) captured else factory.createAudioTrack(SourceKind.MIC.trackId, gain.source)
        // The audio module goes on without a microphone pulled out and says nothing; the device list tells.
        val unplugged = object : DeviceChangeListener {
            override fun deviceConnected(device: Device) = Unit
            override fun deviceDisconnected(device: Device) {
                val used = recordingFrom ?: return
                if (MediaDevices.getAudioCaptureDevices().none { it.descriptor == used.descriptor }) ended()
            }
        }
        MediaDevices.addDeviceChangeListener(unplugged)
        openMics++
        JvmAudioTrack(track, onDispose = {
            openMics--
            MediaDevices.removeDeviceChangeListener(unplugged)
            release(track)
            if (gain != null) {
                gain.close()
                release(captured)
            }
        })
    }

    /** On Linux [routing] leaves this to the sound server. */
    override val audioDeviceChanges: Flow<Unit> =
        if (audioModule is HeadlessAudioDeviceModule || routing != null) emptyFlow()
        else callbackFlow {
            val listener = object : DeviceChangeListener {
                override fun deviceConnected(device: Device) {
                    trySend(Unit)
                }

                override fun deviceDisconnected(device: Device) {
                    if (MediaDevices.getAudioRenderDevices().none { it.descriptor == playingOn?.descriptor }) playingOn = null
                    trySend(Unit)
                }
            }
            MediaDevices.addDeviceChangeListener(listener)
            // The listener says nothing when only the default changes.
            launch {
                var before = defaultAudioDevices()
                while (true) {
                    delay(config.defaultDeviceCheck)
                    val now = defaultAudioDevices()
                    if (now != before) trySend(Unit)
                    before = now
                }
            }
            awaitClose { MediaDevices.removeDeviceChangeListener(listener) }
        }.conflate().flowOn(Dispatchers.IO)

    private fun defaultAudioDevices(): Pair<String?, String?> =
        MediaDevices.getDefaultAudioCaptureDevice()?.descriptor to MediaDevices.getDefaultAudioRenderDevice()?.descriptor

    override fun followAudioDevices(recording: Boolean, playing: Boolean) {
        val speaker = speakerToUse()
        if (speaker != null && speaker.descriptor != playingOn?.descriptor) playOn(speaker, playing)
        val microphones = MediaDevices.getAudioCaptureDevices()
        if (recording && microphones.any { it.descriptor == recordingFrom?.descriptor }) followMicrophone()
    }

    /** The chosen speaker while it is connected, otherwise the system's default; null without any. */
    private fun speakerToUse(): AudioDevice? =
        MediaDevices.getAudioRenderDevices().firstOrNull { it.toMediaDevice(MediaDeviceKind.SPEAKER).id == chosenSpeaker }
            ?: MediaDevices.getDefaultAudioRenderDevice()

    /** Has the audio module record from the microphone calls should use now; throws when none is connected. */
    private fun followMicrophone() {
        val connected = MediaDevices.getAudioCaptureDevices()
        val default = MediaDevices.getDefaultAudioCaptureDevice()?.descriptor
        val wanted = connected.firstOrNull { it.toMediaDevice(MediaDeviceKind.MIC).id == chosenMicrophone }
            ?: connected.firstOrNull { it.descriptor == default }
            ?: connected.firstOrNull()
            ?: throw IllegalStateException("No microphone is connected")
        if (wanted.descriptor != recordingFrom?.descriptor) recordFrom(wanted, active = openMics > 0)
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
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack =
        withContext(Dispatchers.IO) {
            val hint = contentHint(content)
            when (device.value.substringBefore(':')) {
                "camera" -> openCamera(device, format, hint, ended)
                "screen", "window" -> openScreen(device, format, hint, still, ended)
                else -> throw MediaDeviceGoneException(device)
            }
        }

    override fun hardwareVideoCodecs(): Set<VideoCodec> =
        videoEncoders.hardwareCodecs.mapNotNull { info ->
            VideoCodec.entries.firstOrNull { it.name.equals(info.name, ignoreCase = true) }
        }.toSet()

    private fun contentHint(content: VideoContent): VideoContentHint = when (content) {
        VideoContent.DETAIL -> VideoContentHint.DETAIL
        VideoContent.MOTION -> VideoContentHint.MOTION
    }

    private fun openCamera(
        device: MediaDeviceId,
        format: VideoFormat,
        hint: VideoContentHint,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack {
        val camera = MediaDevices.getVideoCaptureDevices().firstOrNull { it.toMediaDevice(MediaDeviceKind.CAMERA).id == device }
            ?: throw MediaDeviceGoneException(device)
        val source = VideoDeviceSource()
        return releasingOnFailure(source::dispose) {
            source.setVideoCaptureDevice(camera)
            source.setVideoCaptureCapability(capability(camera, format))
            source.start()
            val track = factory.createVideoTrack(SourceKind.CAMERA.trackId, source)
                .apply { setContentHint(hint) }
            // The source of a camera pulled out goes on without frames and says nothing; the device list tells.
            val unplugged = object : DeviceChangeListener {
                override fun deviceConnected(device: Device) = Unit
                override fun deviceDisconnected(device: Device) {
                    if (device is VideoDevice && device.descriptor == camera.descriptor) ended()
                }
            }
            MediaDevices.addDeviceChangeListener(unplugged)
            JvmVideoTrack(track, onDispose = {
                MediaDevices.removeDeviceChangeListener(unplugged)
                release(track)
                source.stop()
                source.dispose()
            })
        }
    }

    /**
     * A screen or window still listed; on Wayland, starting it opens the portal dialog. The Wayland placeholder gets
     * a new id with every listing, so a picked placeholder opens as the one listed now. The capturer hands over a screen
     * that stands still like any other, so its frames go on to the track that is sent only while [still] lets them.
     */
    private fun openScreen(
        device: MediaDeviceId,
        format: VideoFormat,
        hint: VideoContentHint,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack {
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
            val captured = releasingOnFailure(source::dispose) {
                source.setSourceId(listed.id.value.substringAfter(':').toLong(), kind == MediaDeviceKind.WINDOW)
                source.setFrameRate(format.frameRate.takeIf { it < VideoFormat.MAX_FRAME_RATE } ?: displayFrameRate())
                format.maxSize?.let { source.setMaxFrameSize(it.width, it.height) }
                source.start()
                factory.createVideoTrack(SourceKind.SCREEN.trackId, source)
            }
            val stopCapture = {
                release(captured)
                source.stop()
                source.dispose()
            }
            if (portal != null && !awaitPick(captured, portal)) {
                stopCapture()
                throw ScreenPickCancelledException()
            }
            // The source ends its track when the window closes or the user stops the share in the system's own controls.
            // The listener hears only what happens from now on.
            captured.addTrackEndedListener { ended() }
            if (captured.state == MediaStreamTrackState.ENDED) ended()
            return heldBack(captured, hint, still, onDispose = stopCapture)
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
    private fun awaitPick(track: VideoTrack, portal: PortalResponses): Boolean {
        val firstFrame = VideoTrackSink { frame ->
            frame.release()
            portal.picked.complete(true)
        }
        track.addSink(firstFrame)
        try {
            return portal.picked.get(config.pickerTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return false
        } finally {
            track.removeSink(firstFrame)
        }
    }

    /** How many times a second the fastest display draws; 60 where the system doesn't say. */
    private fun displayFrameRate(): Int {
        val rates = try {
            GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices.map { it.displayMode.refreshRate }
        } catch (_: HeadlessException) {
            emptyList()
        }
        return rates.maxOrNull()?.takeIf { it > 0 }?.coerceAtMost(VideoFormat.MAX_FRAME_RATE) ?: 60
    }

    private fun capability(camera: VideoDevice, format: VideoFormat): VideoCaptureCapability {
        val supported = MediaDevices.getVideoCaptureCapabilities(camera)
            .map { CameraMode(it.width, it.height, it.frameRate) }
        val mode = cameraMode(supported, format)
        return VideoCaptureCapability(mode.width, mode.height, mode.frameRate)
    }

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        chosenMicrophone = device
        val chosen = audioDevice(device, MediaDeviceKind.MIC, MediaDevices.getAudioCaptureDevices())
            ?: MediaDevices.getDefaultAudioCaptureDevice() ?: return
        recordFrom(chosen, active)
    }

    /**
     * Switches the audio module to [microphone]. It switches only while stopped: an [active] capture restarts, on the
     * old device if the stop or the switch failed, and any other starts when a track is next sent.
     */
    private fun recordFrom(microphone: AudioDevice, active: Boolean) {
        try {
            audioModule.stopRecording()
            audioModule.setRecordingDevice(microphone)
            routing?.recordFrom(microphone.descriptor)
            recordingFrom = microphone
        } finally {
            if (active) {
                audioModule.initRecording()
                audioModule.startRecording()
            }
        }
    }

    override fun audioApps(): List<AudioApp> = desktopAudio?.apps(ProcessHandle.current()).orEmpty()

    override fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack {
        val capture = desktopAudio
            ?: throw UnsupportedOperationException("No desktop sound capture on ${System.getProperty("os.name")}")
        val source = CustomAudioSource()
        val track = factory.createAudioTrack(SourceKind.SCREEN_AUDIO.trackId, source)
        val releaseTrack = {
            release(track)
            source.dispose()
        }
        val running = releasingOnFailure(releaseTrack) {
            // The source guards its sinks itself, so senders may take or drop the track while it pushes.
            capture.start(target, ProcessHandle.current(), ended) { block ->
                source.pushAudio(block, 16, SAMPLE_RATE, CHANNELS, BLOCK_FRAMES)
            }
        }
        return JvmAudioTrack(track, onDispose = {
            running.close()
            releaseTrack()
        })
    }

    override fun limitedTrack(
        track: WebRtcMedia.VideoTrack,
        content: VideoContent,
        limit: VideoLimit,
    ): WebRtcMedia.VideoTrack =
        // Its sender holds it to the frame rate and the bitrate (tuneSender).
        forwarding(track.getNative(), track.id, contentHint(content), limit.maxSize)

    /** [captured], a screen, as the track that is sent: without the frames that show nothing new, unless [still] lets them. */
    internal fun heldBack(
        captured: VideoTrack,
        hint: VideoContentHint,
        still: StillPicture,
        onDispose: () -> Unit,
    ): WebRtcMedia.VideoTrack {
        val changes = PictureChanges()
        return forwarding(captured, SourceKind.SCREEN.trackId, hint, onDispose = onDispose) { frame ->
            if (changes.changed(frame.buffer.toI420())) still.sendAgain()
            still.passes()
        }
    }

    /** A track [id] with a source of its own that passes on the frames of [from] that [passes] lets through, shrunk to fit [most]. */
    private fun forwarding(
        from: VideoTrack,
        id: String,
        hint: VideoContentHint,
        most: MediaSize? = null,
        onDispose: () -> Unit = {},
        passes: (NativeFrame) -> Boolean = { true },
    ): JvmVideoTrack {
        val source = CustomVideoSource()
        val track = factory.createVideoTrack(id, source).apply { setContentHint(hint) }
        val frames = VideoTrackSink { frame ->
            try {
                if (passes(frame)) pushWithin(most, frame, source)
            } finally {
                frame.release()
            }
        }
        from.addSink(frames, VideoFrameAccess.SHARED)
        return JvmVideoTrack(track, onDispose = {
            from.removeSink(frames)
            release(track)
            source.dispose()
            onDispose()
        })
    }

    /** Pushes [frame] to [source], shrunk to fit [most]. */
    private fun pushWithin(most: MediaSize?, frame: NativeFrame, source: CustomVideoSource) {
        val size = MediaSize(frame.buffer.width, frame.buffer.height)
        val sent = if (most == null) size else fitted(size, most)
        if (sent == size) {
            source.pushFrame(frame)
            return
        }
        val shrunk = frame.buffer.cropAndScale(0, 0, size.width, size.height, sent.width, sent.height)
        try {
            source.pushFrame(NativeFrame(shrunk, frame.rotation, frame.timestampNs))
        } finally {
            shrunk.release()
        }
    }

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit {
        val native = track.getNative()
        val scratch = PixelScratch()
        // Each frame holds a reference to its buffer, the capturer's own for a shared one, until released: one kept
        // starves a capturer with a fixed pool after its first frame.
        val sink = VideoTrackSink { frame ->
            try {
                frames(JvmVideoFrame(frame, scratch))
            } finally {
                frame.release()
            }
        }
        native.addSink(sink)
        return { native.removeSink(sink) }
    }

    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        chosenSpeaker = device
        val chosen = audioDevice(device, MediaDeviceKind.SPEAKER, MediaDevices.getAudioRenderDevices())
            ?: MediaDevices.getDefaultAudioRenderDevice() ?: return
        playOn(chosen, active)
    }

    /** Switches the audio module and the tone to [speaker]; an [active] playout restarts, as in [recordFrom]. */
    private fun playOn(speaker: AudioDevice, active: Boolean) {
        try {
            if (active) audioModule.stopPlayout()
            audioModule.setPlayoutDevice(speaker)
            routing?.playOn(speaker.descriptor)
            playingOn = speaker
        } finally {
            if (active) {
                audioModule.initPlayout()
                audioModule.startPlayout()
            }
        }
        tone?.moveTo(speaker)
    }

    override fun playTone(samples: ShortArray?) {
        tone?.stop()
        tone = null
        if (samples == null || audioModule is HeadlessAudioDeviceModule) return
        val speaker = speakerToUse() ?: return
        tone = LoopedTone(samples).also { it.moveTo(speaker) }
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
        playTone(null)
        engine.close()
        idleConnection?.close()
        factory.dispose()
        audioModule.dispose()
        routing?.close()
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
            if (!isNativeFailure(e)) throw e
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
            when {
                !withSound -> HeadlessAudioDeviceModule()
                DesktopOs.current == DesktopOs.WINDOWS -> withoutWindowsEchoCanceller { AudioDeviceModule() }
                else -> AudioDeviceModule()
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

/** Runs [block]; when it fails in any way, a native [Error] included, [release] runs before the failure goes on. */
private inline fun <T> releasingOnFailure(release: () -> Unit, block: () -> T): T =
    try {
        block()
    } catch (e: Throwable) {
        release()
        throw e
    }
