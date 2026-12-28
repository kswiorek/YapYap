package org.yapyap.testfixtures

import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.VoiceLimit
import kotlin.uuid.Uuid

/**
 * Media tracks for tests that carry no media: no local source, remote streams get fresh ids and are forgotten.
 */
internal object NoopMediaTracks : MediaTracks {
    override fun local(source: LocalSourceId): WebRtcMedia.Track? = null

    override fun encoding(source: LocalSourceId): SenderEncoding? = null

    override val encodingChanges: Flow<Unit> = emptyFlow()

    override val voiceLimit: StateFlow<VoiceLimit?> = MutableStateFlow(null)

    override fun attached(source: LocalSourceId) = Unit

    override fun remoteAdded(track: WebRtcMedia.Track, senderTrack: String): RemoteStreamId = RemoteStreamId(Uuid.random())

    override fun remoteEnded(stream: RemoteStreamId) = Unit
}

/** An [IceServerSource] that offers no network ICE servers: tests use the configured ones only. */
internal val NoOfferedIceServers: IceServerSource = IceServerSource { emptyList() }
