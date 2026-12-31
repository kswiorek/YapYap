package org.yapyap.media

import kotlinx.coroutines.flow.StateFlow

/** A running mic test ([Media.micTest]); closing it releases the microphone and the loopback call. */
public interface MicTest : AutoCloseable {
    /** The microphone's level as it would be sent, 0.0 (silence) to 1.0 (full scale), about 10× a second. */
    public val level: StateFlow<Float>

    /** [level] without the input gain ([Media.setInputGain]): what [VoiceGate.VoiceActivity.loudness] is compared with. */
    public val inputLevel: StateFlow<Float>

    /**
     * The loopback call delivered the microphone, so [setPlayback] can be heard. It may stay false on a machine
     * with no network interface up (docs/modules/av/design.md §13.3); the level shows regardless.
     */
    public val playbackAvailable: StateFlow<Boolean>

    /**
     * The gate is open: speech heard under [VoiceGate.VoiceActivity], always under [VoiceGate.PushToTalk]. Playback
     * lets through only what the gate does.
     */
    public val speaking: StateFlow<Boolean>

    /** Plays the microphone back, processed as peers would hear it; off at start. */
    public fun setPlayback(on: Boolean)
}
