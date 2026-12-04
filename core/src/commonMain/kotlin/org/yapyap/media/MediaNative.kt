package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.flow.Flow

/**
 * The platform's native media stack (docs/av/design.md §8.1), a `Platform` primitive: the WebRTC engine,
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
     * Opens the default microphone as a local audio track whose id is [org.yapyap.protocol.envelopes.MediaRole.MIC]'s,
     * built on the engine's factory. Closing the track releases its native object. Throws when there is no
     * microphone or it cannot be opened.
     */
    suspend fun openMic(options: AudioOptions): WebRtcMedia.AudioTrack

    /**
     * Opens the camera [device] as a local video track whose id is [org.yapyap.protocol.envelopes.MediaRole.CAMERA]'s,
     * built on the engine's factory, captured at the closest format at or below [quality]. Closing the track stops
     * the capture. Throws [MediaDeviceGoneException] when [device] is not a connected camera, and otherwise when
     * it cannot be opened.
     */
    suspend fun openCamera(device: MediaDeviceId, quality: CaptureQuality): WebRtcMedia.VideoTrack

    /**
     * Captures microphones from [device] (null: the system's default), for every microphone track at once: the
     * platform's audio module has one input. [active] says a microphone track is open, so capture restarts on
     * the new device; otherwise it starts there when a track first needs it. Blocks on the audio system, so it
     * never runs on the GUI's thread. Throws when [device] is not a connected microphone.
     */
    fun setRecordingDevice(device: MediaDeviceId?, active: Boolean)

    /** Plays received audio on [device] (null: the system's default), as [setRecordingDevice] does for input. */
    fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean)
}
