package org.yapyap.crypto.e2ee.manager

import kotlinx.coroutines.flow.Flow
import org.yapyap.protocol.PeerId

/**
 * Boundary for 1-on-1 encrypted messaging. The wire format (SessionWireFrame + codec) is fully
 * encapsulated here: callers pass plaintext bytes and receive encoded frame bytes (and vice versa),
 * without knowing the crypto session wire format.
 */
internal interface CryptoSessionManager {
    /**
     * Peers whose frames we could not open, so that our session with them was given up: the next message we encrypt
     * for one starts a new session. Until some message reaches the peer it keeps using the old one, so the collector
     * sends it one. Hot and lossy: a peer that missed out is named again at its next frame that does not open.
     */
    val sessionRestarts: Flow<PeerId>

    /** Encrypt [bytes] for [remoteDeviceId] and return the encoded session wire frame bytes. */
    suspend fun encryptMessage(
        remoteDeviceId: PeerId,
        bytes: ByteArray,
    ): ByteArray

    /** Decrypt an encoded session wire frame ([frameBytes]) from [remoteDeviceId] into plaintext. */
    suspend fun decryptMessage(
        remoteDeviceId: PeerId,
        frameBytes: ByteArray,
    ): ByteArray
}
