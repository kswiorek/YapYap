package org.yapyap.transport.webrtc.backend

import io.ktor.client.webrtc.WebRtcPeerConnection

/** Media on iOS is not built yet (docs/modules/av/design.md §13.5); a received track keeps its own id there. */
internal actual fun receiverMid(connection: WebRtcPeerConnection, trackId: String): String? = null
