package org.yapyap.media

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.Bitrate

/**
 * The devices and, with the media work that follows, the local sources and remote streams of calls
 * (docs/modules/av/design.md §8.1, §12.3). Ids cross the layers; native objects never leave the core.
 */
public interface Media {
    /** This device's microphones, speakers and cameras; empty until first collected, kept current while collected. */
    public val devices: StateFlow<List<MediaDevice>>

    /**
     * True while a call into the platform's media stack has gone unanswered far longer than any should
     * (docs/modules/av/design.md §8.1): the audio or video system stopped responding, as libwebrtc's PulseAudio module does
     * when a recording stream never starts. Sound, video and joining calls stay stuck until YapYap restarts;
     * false again if the call returns after all.
     */
    public val stalled: StateFlow<Boolean>

    /**
     * The screens and windows that can be shared now, listed on each call: windows come and go without a device
     * event, so they are not in [devices]. On Wayland one [MediaDevice.systemPicker] entry per kind stands for the
     * portal dialog.
     */
    public suspend fun listScreens(): List<MediaDevice>

    /**
     * Opens [device], a [MediaDeviceKind.CAMERA] from [devices] or a screen or window from [listScreens], captured at
     * [format] (for a screen, the largest frame size and the frame rate) and encoded for its [content]. The source is
     * the caller's until it hands it to a call (`CallService.publish`), which then closes it; a preview-only source the
     * caller closes itself ([close]).
     */
    public suspend fun open(device: MediaDeviceId, format: VideoFormat, content: VideoContent): OpenResult

    /** The codecs this device's GPU encodes; empty where every video is encoded in software. */
    public fun hardwareVideoCodecs(): Set<VideoCodec>

    /** How video is sent from now on: the codecs to prefer, from the next track sent, and the upload budget, at once. */
    public fun setVideoSettings(settings: VideoSettings)

    /**
     * The most each voice is sent in from now on, this device's to every peer and every peer's to it, at once also
     * mid-call (docs/modules/av/design.md §9.7); null: no limit. Between two people the lower limit counts. A share's sound
     * is not a voice.
     */
    public fun setVoiceLimit(limit: Bitrate?)

    /**
     * Amplifies every microphone by [gain] from now on, 0 to 5 with 1 as it is, at once also mid-call and in a mic test. It
     * comes on top of [AudioOptions.autoGain], last before sending, and is limited so that a loud voice does not distort.
     * When a [VoiceGate] opens stays the same.
     */
    public fun setInputGain(gain: Double)

    /**
     * The apps playing sound now, YapYap left out: the choices for [DesktopAudio.App]. Empty where the platform
     * cannot capture desktop sound.
     */
    public suspend fun listAudioApps(): List<AudioApp>

    /**
     * Opens the desktop's sound as [target] says, as a source for `CallService.publish` as SCREEN_AUDIO; apps that
     * start playing later are taken in too. [OpenResult.Failed] where the platform cannot capture desktop sound
     * (the share goes out silent). Owned like [open]'s sources.
     */
    public suspend fun openDesktopAudio(target: DesktopAudio): OpenResult

    /**
     * Sends [source]'s frames to [frames] (a preview of a camera or our screen), on the media stack's threads, one at a
     * time, until the subscription is closed or the source is. A screen that stands still sends none, so its first is a
     * copy of what it shows. Null when [source] is closed or is not video. The native
     * track never leaves the core: it adds and removes the renderer in order with the track's own native calls.
     */
    public fun showVideo(source: LocalSourceId, frames: (VideoFrame) -> Unit): VideoSubscription?

    /** Sends a received [stream]'s frames to [frames], as for a local source, until closed or the stream ends. */
    public fun showVideo(stream: RemoteStreamId, frames: (VideoFrame) -> Unit): VideoSubscription?

    /** Closes [source]; senders still holding it go blank. Unknown or closed sources are ignored. */
    public fun close(source: LocalSourceId)

    /**
     * Plays received audio on [device], a [MediaDeviceKind.SPEAKER] from [devices]; null for the system's
     * default. Takes effect at once, also mid-call. The choice is the GUI's to save; the core forgets it at stop.
     */
    public fun setPlayoutDevice(device: MediaDeviceId?)

    /**
     * Plays the tone a caller hears while it rings at the other end, over and over until switched off, where received
     * audio plays ([setPlayoutDevice]). Silent where the sound cannot be played.
     */
    public fun setDialingTone(on: Boolean)

    /**
     * Starts a mic test (docs/modules/av/design.md §12.4.9): the chosen microphone (`CallService.setInput`) opened with
     * [audio], sent through a local loopback call, so its [MicTest.level] and, with playback on, what peers would
     * hear; [gate] says when it is heard, as the call's microphone is gated. Null when the microphone cannot be
     * opened. The caller closes it.
     */
    public suspend fun micTest(audio: AudioOptions, gate: VoiceGate): MicTest?
}
