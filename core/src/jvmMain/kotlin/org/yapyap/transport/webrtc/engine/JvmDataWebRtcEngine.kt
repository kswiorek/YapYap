package org.yapyap.transport.webrtc.engine

import dev.onvoid.webrtc.PeerConnectionFactory
import io.ktor.client.webrtc.*

/**
 * The desktop engine: Ktor's JVM engine on a plain webrtc-java factory. Data channels only for now: it
 * opens no audio or video device (Ktor's default track factory would open the default microphone), and
 * closing it disposes the native factory it owns.
 */
internal fun jvmDataWebRtcEngine(): WebRtcEngine {
    val factory = PeerConnectionFactory()
    val engine = JvmWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoMediaTracks
    }
    return object : WebRtcEngine by engine {
        override fun close() {
            engine.close()
            factory.dispose()
        }
    }
}

/** Media tracks come with the AV work (the `media` service); until then, asking for one is a bug. */
private object NoMediaTracks : MediaTrackFactory {
    override suspend fun createAudioTrack(constraints: WebRtcMedia.AudioTrackConstraints): WebRtcMedia.AudioTrack =
        error("Media tracks are not supported yet")

    override suspend fun createVideoTrack(constraints: WebRtcMedia.VideoTrackConstraints): WebRtcMedia.VideoTrack =
        error("Media tracks are not supported yet")
}
