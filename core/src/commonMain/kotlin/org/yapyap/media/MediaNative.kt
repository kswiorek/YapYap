package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.flow.Flow
import kotlin.time.Duration
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * The platform's native media stack (docs/modules/av/design.md §8.1), a `Platform` primitive: the WebRTC engine,
 * built around the native factory that local media tracks will share, and the devices the platform offers.
 * It lives as long as the node; the transport borrows [engine] and never closes it.
 */
internal interface MediaNative : AutoCloseable {
    val engine: WebRtcEngine

    /**
     * The capture and playout devices, re-emitted when one is connected or disconnected. Listing touches the
     * platform's audio and video system, so it runs only while collected.
     */
    fun devices(): Flow<List<MediaDevice>>

    /**
     * Opens the microphone, the one [setRecordingDevice] chose while it is connected and otherwise the system's default,
     * as a local audio track whose id is [org.yapyap.protocol.envelopes.SourceKind.MIC]'s, built on the engine's
     * factory. Closing the track releases its native object. Throws when there is no microphone or it cannot be opened.
     * [ended] is called, on any thread, when the microphone stops recording by itself (unplugged, or its recording
     * failed), and may be called again; the track is still the caller's to close.
     */
    suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack

    /** The user's amplification of every microphone opened here, now and later. */
    val inputGain: InputGain

    /** The screens and windows that can be shared now; blocks on the platform's window system. */
    fun screens(): List<MediaDevice>

    /**
     * Lets the user agree to share [device] where the platform does not say that they dismissed its picker (iOS), so
     * that waiting for them would hold up the media queue: called before [openVideo], off the queue, and returns once
     * [device] can be opened. Throws [ScreenPickCancelledException] when nobody answered, or a newer pick replaced this
     * one. Elsewhere it does nothing.
     */
    suspend fun awaitPick(device: MediaDeviceId) = Unit

    /**
     * Opens [device], a camera from [devices] or a screen or window from [screens], as a local video track on the
     * engine's factory, whose id is the role's ([org.yapyap.protocol.envelopes.SourceKind.CAMERA] or `SCREEN`), and
     * encoded for [content]: a camera in its [cameraMode] for [format], or scaled to it where the platform does that, a
     * screen at most [format]'s size and frame rate, or as often as the displays draw without one.
     * Closing the track stops the capture. A screen behind the system's picker (Wayland's portal, a phone's dialog)
     * returns once the user picked one, throwing [ScreenPickCancelledException] when they dismissed it or left it open
     * for [MediaConfig.pickerTimeout]. A screen whose picture does not change goes out only when [still] lets it.
     * Throws [MediaDeviceGoneException] when [device] is not there any more, and otherwise when it cannot be opened.
     * [ended] is called, on any thread, when the system stops the capture by itself (the system's own "stop sharing", a
     * shared window closed, a camera unplugged or taken by another app), and may be called again; the track is still
     * the caller's to close.
     */
    suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack

    /**
     * A second local track of [track]'s frames, for viewers who take no more than [limit]: the same id and [content], but a source of its
     * own, as libwebrtc turns a source down for all its senders to what the most limited one wants. Close it before
     * [track], which it leaves open. Runs only on the media queue, as [addVideoSink] does.
     */
    fun limitedTrack(track: WebRtcMedia.VideoTrack, content: VideoContent, limit: VideoLimit): WebRtcMedia.VideoTrack

    /** The codecs the engine's encoder factory encodes on the GPU here; empty without hardware encoders. */
    fun hardwareVideoCodecs(): Set<VideoCodec>

    /** The apps playing sound now, our own process left out; blocks on the audio system. Empty without capture. */
    fun audioApps(): List<AudioApp>

    /**
     * Opens the desktop's sound as [target] says, as a local audio track on the engine's factory whose id is
     * [org.yapyap.protocol.envelopes.SourceKind.SCREEN_AUDIO]'s. The audio module records only the microphone, so
     * this is our own capture pushed into the track. Closing the track stops the capture. Blocks on the audio
     * system; throws where the platform cannot capture desktop sound, or when it fails. [ended] is called as
     * [openVideo]'s is, when the capture stops by itself (the sound server went away).
     */
    fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack

    /**
     * Starts handing [track]'s frames to [frames] on the platform's decode thread; the returned call stops them.
     * Both touch the native track's renderers, which are unguarded, so they run only on the media queue.
     */
    fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit

    /**
     * Captures microphones from [device] (null: the system's default), for every microphone track at once: the
     * platform's audio module has one input. [active] says a microphone track is open, so capture restarts on
     * the new device; otherwise it starts there when a track first needs it. Blocks on the audio system, so it
     * never runs on the GUI's thread. Throws when [device] is not a connected microphone, leaving the input as it was;
     * it stays the choice for the next [openMic].
     */
    fun setRecordingDevice(device: MediaDeviceId?, active: Boolean)

    /** Plays received audio on [device] (null: the system's default), as [setRecordingDevice] does for input. */
    fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean)

    /**
     * Emits when a microphone or speaker came or went, or the system's default changed, and [followAudioDevices] may have
     * something to move. Never where the system moves the sound itself.
     */
    val audioDeviceChanges: Flow<Unit>

    /**
     * Moves the sound to the devices calls should use now: the chosen ones while they are connected, otherwise the
     * system's defaults. [recording] and [playing] say what is active, as in [setRecordingDevice]. A microphone that is
     * gone is left to the track's `ended` ([openMic]).
     */
    fun followAudioDevices(recording: Boolean, playing: Boolean)

    /**
     * Plays [samples] (one channel at [TONE_SAMPLE_RATE]) over and over where received audio plays, following
     * [setPlayoutDevice], in place of what it played before; null stops. Closing the stack stops it too.
     */
    fun playTone(samples: ShortArray?)

    /**
     * Plays received [track] at [volume] (0 to 10, 1 as received): the mixer's gain for that stream, so echo
     * cancellation still hears what plays.
     */
    fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double)

    /**
     * Speech starting and ending in the microphone's audio after processing, as libwebrtc's voice detector hears it:
     * [threshold] is the voice probability from which audio counts, [hangover] how long speech lasts after the voice
     * stops. Reports only the changes, and only while the microphone records. Collecting adds the listener and closing
     * the flow removes it. Null on a platform whose library has no detector (Android's).
     */
    fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>?
}
