package org.yapyap.transport.webrtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.yapyap.protocol.PeerId
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [block] on a started [DefaultWebRtcTransport] over a recording backend. Real time: the transport collects the
 * backend on its own threads, so a test waits for what it expects under the one timeout.
 */
internal fun webRtcTransportTest(
    self: PeerId,
    block: suspend CoroutineScope.(DefaultWebRtcTransport, RecordingWebRtcBackend) -> Unit,
) = runBlocking {
    val backend = RecordingWebRtcBackend()
    val transport = DefaultWebRtcTransport(backend)
    transport.start(self)
    try {
        withTimeout(10.seconds) { block(transport, backend) }
    } finally {
        transport.stop()
    }
}
