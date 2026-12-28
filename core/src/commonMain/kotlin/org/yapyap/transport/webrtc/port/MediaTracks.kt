package org.yapyap.transport.webrtc.port

import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.types.SenderEncoding

/**
 * Where the WebRTC backend gets local tracks and leaves remote ones (docs/modules/av/design.md §8.1). The media service
 * implements it: it owns every native track, and the layers above pass only the ids.
 */
internal interface MediaTracks {
    /** The local track behind [source]; null once the source is closed. */
    fun local(source: LocalSourceId): WebRtcMedia.Track?

    /** How [source] is sent when it is video; null for audio, or once the source is closed. */
    fun encoding(source: LocalSourceId): SenderEncoding?

    /**
     * The most bits a second all video is sent in together, split evenly between every video each connection is sent;
     * null: no cap. The video being sent follows a change.
     */
    val uploadBudget: StateFlow<Int?>

    /** Takes in a track a peer started sending us; the returned id names it from here on. */
    fun remoteAdded(track: WebRtcMedia.Track): RemoteStreamId

    /**
     * The stream ended: the peer removed it or the connection closed. The track stays the connection's (never
     * disposed here); what the media service put on it, its renderers, comes off.
     */
    fun remoteEnded(stream: RemoteStreamId)
}
