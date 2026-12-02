package org.yapyap.crypto.e2ee

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.PeerId

/**
 * One mutex per peer device, shared by everything that reads and writes that peer's crypto
 * session state (the session manager and crypto maintenance), so a maintenance sweep never
 * interleaves with an encrypt or decrypt for the same peer.
 */
internal class CryptoPeerLocks {
    private val registryMutex = Mutex()
    private val locks = mutableMapOf<String, Mutex>()

    suspend fun <T> withPeerLock(peerDeviceId: PeerId, block: suspend () -> T): T {
        val mutex = registryMutex.withLock {
            locks.getOrPut(peerDeviceId.id) { Mutex() }
        }
        return mutex.withLock { block() }
    }
}
