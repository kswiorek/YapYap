package org.yapyap.transport.webrtc.port

import io.ktor.client.webrtc.WebRtcMedia
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId

/**
 * Where the WebRTC backend gets local tracks and leaves remote ones (docs/av/design.md §8.1). The media service
 * implements it: it owns every native track, and the layers above pass only the ids.
 */
internal interface MediaTracks {
    /** The local track behind [source]; null once the source is closed. */
    fun local(source: LocalSourceId): WebRtcMedia.Track?

    /**
     * Runs [change] to a connection's senders (adding or replacing a local track, detaching one, closing the
     * connection) while no pushed source delivers audio: webrtc-java's pushed audio source keeps its sinks
     * unguarded, and a sender taking or letting go of its track adds or removes one.
     */
    suspend fun <T> changingSenders(change: suspend () -> T): T

    /** Takes in a track a peer started sending us; the returned id names it from here on. */
    fun remoteAdded(track: WebRtcMedia.Track): RemoteStreamId

    /**
     * The stream ended: the peer removed it or the connection closed. The track stays the connection's (never
     * disposed here); what the media service put on it, its renderers, comes off.
     */
    fun remoteEnded(stream: RemoteStreamId)
}
