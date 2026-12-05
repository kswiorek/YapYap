package org.yapyap.testfixtures

import io.ktor.client.webrtc.WebRtcMedia
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.uuid.Uuid

/**
 * Media tracks for tests that carry no media: no local source, remote streams get fresh ids and are forgotten.
 */
internal object NoopMediaTracks : MediaTracks {
    override fun local(source: LocalSourceId): WebRtcMedia.Track? = null

    override fun encoding(source: LocalSourceId): SenderEncoding? = null

    override fun remoteAdded(track: WebRtcMedia.Track): RemoteStreamId = RemoteStreamId(Uuid.random())

    override fun remoteEnded(stream: RemoteStreamId) = Unit
}
