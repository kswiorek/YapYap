package org.yapyap.transport.webrtc.backend

import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import java.lang.reflect.Method

/**
 * Runs [block] on [connection]'s transceivers, read without `PeerConnection.getTransceivers()`: that call first
 * disposes every transceiver wrapper the connection handed out before, the one `addTransceiver` returned included,
 * and with it the sender [addTrackOnOwnTransceiver] gave the transport, whose next `replaceTrack` would then throw
 * (a second call on the same connection, or a microphone reopened in a call). The wrappers read here are this call's
 * own, disposed after [block], which must not keep them.
 */
internal fun <T> withTransceivers(connection: PeerConnection, block: (List<RtpTransceiver>) -> T): T {
    @Suppress("UNCHECKED_CAST")
    val transceivers = nativeGetTransceivers.invoke(connection) as List<RtpTransceiver>
    try {
        return block(transceivers)
    } finally {
        transceivers.forEach { it.dispose() }
    }
}

/** The JNI call behind `getTransceivers()`, which returns fresh wrappers and leaves the connection's own list alone. */
private val nativeGetTransceivers: Method =
    PeerConnection::class.java.getDeclaredMethod("nativeGetTransceivers").apply { isAccessible = true }
