package org.yapyap.media

import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlin.time.Duration
import org.yapyap.protocol.envelopes.VideoLimit

/** A [MediaNative] whose device list the test sets; [activeCollectors] counts how many listings are running. */
internal class FakeMediaNative : MediaNative {
    private val devicesFlow = MutableStateFlow<List<MediaDevice>>(emptyList())

    var activeCollectors: Int = 0
        private set

    override val engine: WebRtcEngine
        get() = error("not used")

    override fun devices(): Flow<List<MediaDevice>> = flow {
        activeCollectors++
        try {
            devicesFlow.collect { emit(it) }
        } finally {
            activeCollectors--
        }
    }

    fun setDevices(devices: List<MediaDevice>) {
        devicesFlow.value = devices
    }

    var closed: Boolean = false
        private set

    override fun close() {
        closed = true
    }

    /** Set by a test to make [openMic] fail as a machine without a microphone would. */
    var micFails: Boolean = false

    /** The options each [openMic] call got, in call order. */
    val micOptions = mutableListOf<AudioOptions>()

    /** The microphone tracks [openMic] handed out, in order. */
    val openedMics = mutableListOf<FakeTrack>()

    /** Ends the last microphone opened, as one pulled out does. */
    var endMic: () -> Unit = {}
        private set

    override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack {
        endMic = ended
        micOptions += options
        if (micFails) throw IllegalStateException("no microphone")
        return FakeTrack("mic").also { openedMics += it }
    }

    /** Set by a test to make [openVideo] find no such camera. */
    var cameraGone: Boolean = false

    /** Set by a test to make [openVideo] fail as a camera another program holds would. */
    var cameraFails: Boolean = false

    /** Every [openVideo] call as (device, format), in call order. */
    val cameraOpens = mutableListOf<Pair<MediaDeviceId, VideoFormat>>()

    /** What each [openVideo] call was opened for, in call order. */
    val videoContents = mutableListOf<VideoContent>()

    /** What holds back the frames of each video opened, in call order. */
    val stillPictures = mutableListOf<StillPicture>()

    /** The video tracks [openVideo] handed out, in order. */
    val openedCameras = mutableListOf<FakeTrack>()

    /** What [screens] lists; set by a test. */
    var screenList: List<MediaDevice> = emptyList()

    override fun screens(): List<MediaDevice> = screenList

    /** Set by a test to make [openVideo] fail the way webrtc-java's natives do: a plain [Error]. */
    var cameraNativeError: Boolean = false

    /** Set by a test to make [openVideo] answer as a dismissed system picker does. */
    var screenPickCancelled: Boolean = false

    /** Set by a test to hold [openVideo] until it completes. */
    var cameraGate: CompletableDeferred<Unit>? = null

    /** Set by a test to make [awaitPick] answer as a picker nobody answered does. */
    var pickUnanswered: Boolean = false

    override suspend fun awaitPick(device: MediaDeviceId) {
        if (pickUnanswered) throw ScreenPickCancelledException()
    }

    /** Ends the last video source opened, as the system does by itself. */
    var endVideo: () -> Unit = {}
        private set

    override suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack {
        endVideo = ended
        cameraOpens += device to format
        videoContents += content
        stillPictures += still
        cameraGate?.await()
        if (cameraGone) throw MediaDeviceGoneException(device)
        if (cameraFails) throw IllegalStateException("camera busy")
        if (cameraNativeError) throw Error("Unhandled Exception")
        if (screenPickCancelled) throw ScreenPickCancelledException()
        val role = if (device.value.startsWith("screen")) "screen" else "camera"
        return FakeTrack(role, WebRtcMedia.TrackType.VIDEO).also { openedCameras += it }
    }

    /** The codecs [hardwareVideoCodecs] reports; set by a test. */
    var hardware: Set<VideoCodec> = emptySet()

    /** The limits [limitedTrack] was asked for, in call order, and the tracks it handed out. */
    val limitedOpens = mutableListOf<Pair<VideoLimit, FakeTrack>>()

    override fun limitedTrack(
        track: WebRtcMedia.VideoTrack,
        content: VideoContent,
        limit: VideoLimit,
    ): WebRtcMedia.VideoTrack = FakeTrack(track.id, WebRtcMedia.TrackType.VIDEO).also { limitedOpens += limit to it }

    override fun hardwareVideoCodecs(): Set<VideoCodec> = hardware

    /** What [audioApps] lists; set by a test. */
    var audioAppList: List<AudioApp> = emptyList()

    override fun audioApps(): List<AudioApp> = audioAppList

    /** Every [openDesktopAudio] target, in call order; [desktopAudioFails] makes it throw. */
    val desktopAudioOpens = mutableListOf<DesktopAudio>()
    var desktopAudioFails: Boolean = false

    /** The tracks [openDesktopAudio] handed out, in order. */
    val openedDesktopAudio = mutableListOf<FakeTrack>()

    /** Ends the last desktop sound opened, as a sound server going away does. */
    var endDesktopAudio: () -> Unit = {}
        private set

    override fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack {
        endDesktopAudio = ended
        desktopAudioOpens += target
        if (desktopAudioFails) throw UnsupportedOperationException("no desktop sound here")
        return FakeTrack("screen-audio").also { openedDesktopAudio += it }
    }

    /** The renderers on each track now, as [addVideoSink] added and its stop removed them. */
    val sinks = mutableMapOf<WebRtcMedia.VideoTrack, MutableList<(VideoFrame) -> Unit>>()

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit {
        sinks.getOrPut(track) { mutableListOf() } += frames
        return { sinks[track]?.remove(frames) }
    }

    /** Every [setRecordingDevice] call as (device, active), in call order. */
    val recordingDevices = mutableListOf<Pair<MediaDeviceId?, Boolean>>()

    /** Every [setPlayoutDevice] call as (device, active), in call order. */
    val playoutDevices = mutableListOf<Pair<MediaDeviceId?, Boolean>>()

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        recordingDevices += device to active
    }

    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        playoutDevices += device to active
    }

    override val audioDeviceChanges = MutableSharedFlow<Unit>()

    /** Every [followAudioDevices] call as (recording, playing), in call order. */
    val followed = mutableListOf<Pair<Boolean, Boolean>>()

    override fun followAudioDevices(recording: Boolean, playing: Boolean) {
        followed += recording to playing
    }

    /** The speech the voice detector reports to every [voiceActivity] collector; set by a test. */
    val speech = MutableSharedFlow<Boolean>(replay = 1)

    /** Every [voiceActivity] threshold asked for, in call order. */
    val voiceThresholds = mutableListOf<Double>()

    /** Set by a test for a platform without a voice detector. */
    var noVoiceDetector: Boolean = false

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? {
        voiceThresholds += threshold
        return speech.takeUnless { noVoiceDetector }
    }

    override val inputGain = InputGain(MediaConfig())

    /** Every [setVolume] call as (track, volume), in call order. */
    val volumes = mutableListOf<Pair<WebRtcMedia.AudioTrack, Double>>()

    /** Whether each [playTone] call started a tone (or stopped it), in call order. */
    val tones = mutableListOf<Boolean>()

    override fun playTone(samples: ShortArray?) {
        tones += samples != null
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        volumes += track to volume
    }
}

/**
 * A local or remote track whose [closed] flag records whether its owner closed it. It is an audio track
 * unless [kind] says otherwise, so the same double serves the video cases too.
 */
internal class FakeTrack(
    override val id: String,
    override val kind: WebRtcMedia.TrackType = WebRtcMedia.TrackType.AUDIO,
) : WebRtcMedia.AudioTrack, WebRtcMedia.VideoTrack {
    override var enabled: Boolean = true
        private set

    var closed: Boolean = false
        private set

    override fun enable(enabled: Boolean) {
        this.enabled = enabled
    }

    override fun close() {
        closed = true
    }
}

/** A frame of 2 by 2 pixels whose every byte is [shade]. */
internal class PlainFrame(private val shade: Byte) : VideoFrame {
    override val width: Int = 2
    override val height: Int = 2

    override fun writeBgra(into: ByteArray) = into.fill(shade)
}
