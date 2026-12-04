package org.yapyap.media

import kotlinx.coroutines.flow.StateFlow

/**
 * The devices and, with the media work that follows, the local sources and remote streams of calls
 * (docs/av/design.md §8.1, §12.3). Ids cross the layers; native objects stay here and in the GUI's renderers.
 */
public interface Media {
    /** This device's microphones, speakers and cameras; empty until first collected, kept current while collected. */
    public val devices: StateFlow<List<MediaDevice>>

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
