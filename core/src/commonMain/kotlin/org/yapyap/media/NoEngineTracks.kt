package org.yapyap.media

import io.ktor.client.webrtc.MediaTrackFactory
import io.ktor.client.webrtc.WebRtcMedia

/** Tracks are built by the [MediaNative] itself; Ktor's own track factory (which opens devices its way) is never used. */
internal object NoEngineTracks : MediaTrackFactory {
    override suspend fun createAudioTrack(constraints: WebRtcMedia.AudioTrackConstraints): WebRtcMedia.AudioTrack =
        error("Tracks are opened through MediaNative")

    override suspend fun createVideoTrack(constraints: WebRtcMedia.VideoTrackConstraints): WebRtcMedia.VideoTrack =
        error("Tracks are opened through MediaNative")
}
