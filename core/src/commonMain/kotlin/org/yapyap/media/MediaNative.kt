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
}
