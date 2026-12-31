package org.yapyap.media

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The media stack's local mechanics (docs/guide.md §2, kind 4): pacing, waits and buffer depths, chained
 * by the composition root like the transport backends' own configs. None of these touches the wire, so
 * they are plain fields, not settings.
 */
internal data class MediaConfig(
    /** How often the mic test reads its level: about ten readings a second (docs/modules/av/design.md §12.4.9). */
    val micTestLevelInterval: Duration = 100.milliseconds,
    /** The voice detector's threshold when a gate gives none: the voice probability from which audio is speech. */
    val voiceActivityThreshold: Double = 0.5,
    /** How long speech lasts after the voice stops, bridging the pauses between words. */
    val voiceActivityHangover: Duration = 400.milliseconds,
    /**
     * What a desktop's microphone is amplified by until its loudness is known. More makes a quiet one audible sooner, and
     * a normal one too loud for its first second.
     */
    val microphoneInitialGainDb: Float = 8f,
    /**
     * How loud [AutoGain.STRONG] lets a desktop microphone's noise become, in dBFS. libwebrtc's own -50 keeps the gain of a
     * noisy, quiet microphone low; louder brings its voice up, and the noise with it.
     */
    val strongGainNoiseDbfs: Float = -40f,
    /** The loudest a microphone goes out with an input gain, in dBFS, and how long its limiter takes to let go ([InputGain]). */
    val inputLimitDbfs: Float = -1f,
    val inputLimitRelease: Duration = 200.milliseconds,
    /** How long a level measured before the input gain counts: past the time libwebrtc's own takes to follow. */
    val inputLevelFresh: Duration = 250.milliseconds,
    /**
     * How long a native media call may run before media counts as stalled ([Media.stalled]); past libwebrtc's own
     * waits (10 s for a recording to start), so only a call that will not return trips it. A call that waits for the
     * platform's picker gets [pickerTimeout] on top.
     */
    val nativeCallStall: Duration = 20.seconds,
    /** How long a platform picker (the Wayland portal's) may stay unanswered before it counts as dismissed. */
    val pickerTimeout: Duration = 120.seconds,
    /** A desktop-capture block that arrives later than this restarts the mixer's clock instead of chasing it. */
    val captureMaxLate: Duration = 200.milliseconds,
    /** Blocks of sound gathered before a capture input starts playing, and the most it keeps while it plays. */
    val capturePrimedBlocks: Int = 3,
    val captureMaxBufferedBlocks: Int = 20,
    /** PulseAudio's main-loop quit retry. */
    val loopQuitRetry: Duration = 50.milliseconds,
    /** WASAPI process-loopback activation: the event wait, the timeout and the buffer. */
    val wasapiWait: Duration = 100.milliseconds,
    val wasapiActivationTimeout: Duration = 5.seconds,
    val wasapiBufferDuration: Duration = 200.milliseconds,
    /** How often the desktop looks whether the system's default microphone or speaker is another one. */
    val defaultDeviceCheck: Duration = 2.seconds,
    /** How often a Core Audio tap looks for processes that started or ended, and for a new sample rate. */
    val tapRefresh: Duration = 1.seconds,
    /**
     * How long a shared screen that stopped changing is still sent ([StillPicture]). A low bitrate takes up to 25 s to get
     * a picture sharp, and the first change after a pause sends the whole picture again, which costs as much as about
     * 30 s without one (docs/modules/av/design.md §9.6).
     */
    val stillPictureWait: Duration = 30.seconds,
    /**
     * How often a `MOTION` share that stands still sends a frame all the same. A receiver asks for the whole picture after
     * 3 s without one, and a share of one frame a second, the fewest there are, has its next only after 2 s.
     */
    val stillPictureRepeat: Duration = 1_500.milliseconds,
    /** How soon a phone's capture, which hands over only what changes, offers its last frame again ([StillPicture]). */
    val stillPictureOfferAgain: Duration = 1.seconds,
    /** How often a shared screen is copied for renderers that start while it stands still ([KeptPicture]). */
    val keptPictureInterval: Duration = 1.seconds,
    /** The sound in one packet of a voice held to a limit; each one longer delays the voice by as much. */
    val limitedVoicePacket: Duration = 60.milliseconds,
) {
    init {
        require(micTestLevelInterval > Duration.ZERO) { "micTestLevelInterval must be > 0" }
        require(voiceActivityThreshold > 0.0 && voiceActivityThreshold <= 1.0) {
            "voiceActivityThreshold is in (0, 1]"
        }
        require(voiceActivityHangover >= Duration.ZERO) { "voiceActivityHangover must be >= 0" }
        require(microphoneInitialGainDb >= 0f) { "microphoneInitialGainDb must be >= 0" }
        require(strongGainNoiseDbfs <= 0f) { "strongGainNoiseDbfs must be <= 0" }
        require(inputLimitDbfs <= 0f) { "inputLimitDbfs must be <= 0" }
        require(inputLimitRelease > Duration.ZERO) { "inputLimitRelease must be > 0" }
        require(inputLevelFresh > Duration.ZERO) { "inputLevelFresh must be > 0" }
        require(nativeCallStall > Duration.ZERO) { "nativeCallStall must be > 0" }
        require(pickerTimeout > Duration.ZERO) { "pickerTimeout must be > 0" }
        require(captureMaxLate >= Duration.ZERO) { "captureMaxLate must be >= 0" }
        require(capturePrimedBlocks > 0) { "capturePrimedBlocks must be > 0" }
        require(captureMaxBufferedBlocks >= capturePrimedBlocks) {
            "captureMaxBufferedBlocks must hold the primed blocks"
        }
        require(loopQuitRetry > Duration.ZERO) { "loopQuitRetry must be > 0" }
        require(wasapiWait > Duration.ZERO) { "wasapiWait must be > 0" }
        require(wasapiActivationTimeout > Duration.ZERO) { "wasapiActivationTimeout must be > 0" }
        require(wasapiBufferDuration > Duration.ZERO) { "wasapiBufferDuration must be > 0" }
        require(defaultDeviceCheck > Duration.ZERO) { "defaultDeviceCheck must be > 0" }
        require(tapRefresh > Duration.ZERO) { "tapRefresh must be > 0" }
        require(stillPictureRepeat > Duration.ZERO) { "stillPictureRepeat must be > 0" }
        require(stillPictureOfferAgain > Duration.ZERO) { "stillPictureOfferAgain must be > 0" }
        require(keptPictureInterval > Duration.ZERO) { "keptPictureInterval must be > 0" }
        require(stillPictureWait > keptPictureInterval) {
            "stillPictureWait must leave time to copy the picture that stands still"
        }
    }
}
