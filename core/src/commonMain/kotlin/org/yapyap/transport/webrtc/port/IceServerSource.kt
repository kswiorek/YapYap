package org.yapyap.transport.webrtc.port

import org.yapyap.transport.webrtc.backend.WebRtcIceServerConfig

/**
 * The ICE servers the network's devices offer (docs/modules/headless/plan.md §9.2), read when the WebRTC backend builds a
 * session: a new session uses them after the configured ones. The composition root implements it over the committed
 * device services.
 */
internal fun interface IceServerSource {
    suspend fun offeredIceServers(): List<WebRtcIceServerConfig>
}
