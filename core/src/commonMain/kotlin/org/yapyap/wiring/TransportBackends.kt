package org.yapyap.wiring

import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import org.yapyap.media.DefaultMedia
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.transport.NoWebRtcTransport
import org.yapyap.transport.webrtc.transport.WebRtcTransport

/** The Tor backend for [loopback] mode: the real one on the platform's [networkMonitor], or the loopback stand-in. */
internal fun torBackend(
    loopback: LoopbackTransport,
    networkMonitor: NetworkMonitor?,
    config: StateFlow<TorBackendConfig>,
    torStateRoot: Path,
): TorBackend =
    when (loopback) {
        LoopbackTransport.NONE, LoopbackTransport.WEBRTC ->
            KmpTorBackend(torStateRoot, config = config, networkMonitor = networkMonitor)

        LoopbackTransport.TOR, LoopbackTransport.ALL -> LoopbackTorBackend(config)
    }

/**
 * The direct path for [loopback] mode, on the node's [media] (its engine and local tracks); a node without media (a
 * relay, docs/modules/headless/plan.md §4) has none. A loopback WebRTC backend does not exist yet.
 */
internal fun webRtcTransport(
    loopback: LoopbackTransport,
    media: DefaultMedia?,
    networkMonitor: NetworkMonitor?,
    iceServerSource: IceServerSource,
    config: StateFlow<WebRtcBackendConfig>,
): WebRtcTransport {
    if (media == null) return NoWebRtcTransport()
    return when (loopback) {
        LoopbackTransport.NONE, LoopbackTransport.TOR ->
            DefaultWebRtcTransport(DefaultWebRtcBackend(config, media.engine, networkMonitor, media, iceServerSource))

        LoopbackTransport.WEBRTC, LoopbackTransport.ALL -> error("Loopback WebRTC backend is not yet implemented")
    }
}
