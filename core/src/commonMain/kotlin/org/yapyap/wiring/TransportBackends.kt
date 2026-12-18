package org.yapyap.wiring

import io.ktor.client.webrtc.WebRtcEngine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.io.files.Path
import org.yapyap.transport.network.NetworkMonitor
import org.yapyap.transport.tor.backend.KmpTorBackend
import org.yapyap.transport.tor.backend.LoopbackTorBackend
import org.yapyap.transport.tor.backend.TorBackend
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.port.IceServerSource
import org.yapyap.transport.webrtc.port.MediaTracks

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

/** The WebRTC backend for [loopback] mode, on the node's [engine]. A loopback WebRTC backend does not exist yet. */
internal fun webRtcBackend(
    loopback: LoopbackTransport,
    engine: WebRtcEngine,
    networkMonitor: NetworkMonitor?,
    mediaTracks: MediaTracks,
    iceServerSource: IceServerSource,
    config: StateFlow<WebRtcBackendConfig>,
): WebRtcBackend =
    when (loopback) {
        LoopbackTransport.NONE, LoopbackTransport.TOR ->
            DefaultWebRtcBackend(config, engine, networkMonitor, mediaTracks, iceServerSource)

        LoopbackTransport.WEBRTC, LoopbackTransport.ALL -> error("Loopback WebRTC backend is not yet implemented")
    }
