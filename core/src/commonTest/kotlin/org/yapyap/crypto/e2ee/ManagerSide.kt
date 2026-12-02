package org.yapyap.crypto.e2ee

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.epochSeconds

/** One device's crypto session stack over in-memory stores, for tests that drive two of them against each other. */
internal class ManagerSide(
    val identity: TestPeerIdentity,
    val resolver: TestIdentityResolver,
    val oneTimePreKeys: InMemoryOneTimePreKeyStore,
    val peerOneTimePreKeys: InMemoryPeerOneTimePreKeyStore,
    val store: MapBackedCryptoSessionStore,
    val manager: DefaultCryptoSessionManager,
) {
    val id: PeerId get() = identity.device.deviceId

    suspend fun send(to: ManagerSide, text: String = "m"): ByteArray =
        manager.encryptMessage(to.id, text.encodeToByteArray())

    suspend fun receive(from: ManagerSide, frame: ByteArray): ByteArray =
        manager.decryptMessage(from.id, frame)
}

internal fun managerSide(
    crypto: CryptoProvider,
    local: TestPeerIdentity,
    peer: TestPeerIdentity,
    retiredLocalSignedPreKeys: List<LocalSignedPreKey> = emptyList(),
    clock: FakeClock = FakeClock(epochSeconds(0)),
    peerLocks: CryptoPeerLocks = CryptoPeerLocks(),
): ManagerSide {
    val resolver = TestIdentityResolver(
        local = local,
        peers = mapOf(peer.device.deviceId to peer),
        retiredLocalSignedPreKeys = retiredLocalSignedPreKeys,
    )
    val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
    val peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore()
    val store = MapBackedCryptoSessionStore(oneTimePreKeys)
    val manager = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = store,
        localIdentity = resolver,
        localKeys = resolver,
        peerKeys = resolver,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        cryptoLimits = MutableStateFlow(testCryptoLimits()),
        clock = clock,
        sessionConfig = MutableStateFlow(CryptoSessionConfig()),
        peerLocks = peerLocks,
    )
    return ManagerSide(local, resolver, oneTimePreKeys, peerOneTimePreKeys, store, manager)
}
