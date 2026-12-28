package org.yapyap.transport.webrtc.port

import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.VoiceLimit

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

    /** The most a microphone is sent in, ours to every peer and every peer's to us; null: as Opus likes. */
    val voiceLimit: StateFlow<VoiceLimit?>

    /** A connection that has nothing of [source] yet is sent it from now on. Ignored once the source is closed. */
    fun attached(source: LocalSourceId)

    /**
     * Takes in a track a peer started sending us; the returned id names it from here on. [senderTrack] is the id the
     * peer sends it by, its role, which [track] itself may not carry (docs/modules/av/design.md §13.1).
     */
    fun remoteAdded(track: WebRtcMedia.Track, senderTrack: String): RemoteStreamId

    /**
     * The stream ended: the peer removed it or the connection closed. The track stays the connection's (never
     * disposed here); what the media service put on it, its renderers, comes off.
     */
    fun remoteEnded(stream: RemoteStreamId)
}
