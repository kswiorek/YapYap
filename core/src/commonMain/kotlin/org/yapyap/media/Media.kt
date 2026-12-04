package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId

/**
 * The devices and, with the media work that follows, the local sources and remote streams of calls
 * (docs/av/design.md §8.1, §12.3). Ids cross the layers; native objects stay here and in the GUI's renderers.
 */
public interface Media {
    /** This device's microphones, speakers and cameras; empty until first collected, kept current while collected. */
    public val devices: StateFlow<List<MediaDevice>>

    /**
     * The screens and windows that can be shared now, listed on each call: windows come and go without a device
     * event, so they are not in [devices]. On Wayland one [MediaDevice.systemPicker] entry per kind stands for the
     * portal dialog.
     */
    public suspend fun listScreens(): List<MediaDevice>

    /**
     * Opens [device], a [MediaDeviceKind.CAMERA] from [devices] or a screen or window from [listScreens], captured at
     * [quality] (for a screen, the largest frame size and the frame rate). The source is the caller's
     * until it hands it to a call (`CallService.publish`), which then closes it; a preview-only source the caller
     * closes itself ([close]).
     */
    public suspend fun open(device: MediaDeviceId, quality: CaptureQuality): OpenResult

    /** The local track behind [source], for a preview; null once it is closed. */
    public fun localTrack(source: LocalSourceId): WebRtcMedia.Track?

    /** The received track behind [stream], for a renderer (§8.5); null once it ended. */
    public fun remoteTrack(stream: RemoteStreamId): WebRtcMedia.Track?

    /**
     * Runs [change] to [track]'s renderers (adding or removing a sink) in order with the native calls, and only
     * while the track is open: the native track keeps its sinks unguarded, so a change racing its closing, or
     * reaching it after, would corrupt or touch freed memory. Returns at once; [change] runs on the media thread.
     */
    public fun changeSinks(track: WebRtcMedia.Track, change: () -> Unit)

    /** Closes [source]; senders still holding it go blank. Unknown or closed sources are ignored. */
    public fun close(source: LocalSourceId)

    /**
     * Plays received audio on [device], a [MediaDeviceKind.SPEAKER] from [devices]; null for the system's
     * default. Takes effect at once, also mid-call. The choice is the GUI's to save; the core forgets it at stop.
     */
    public suspend fun setPlayoutDevice(device: MediaDeviceId?)

    /**
     * Starts a mic test (docs/av/design.md §12.4.9): the chosen microphone (`CallService.setInput`) opened with
     * [audio], sent through a local loopback call, so its [MicTest.level] and, with playback on, what peers would
     * hear. Null when the microphone cannot be opened. The caller closes it.
     */
    public suspend fun micTest(audio: AudioOptions): MicTest?
}
