package org.yapyap.crypto.e2ee

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.maintenance.CryptoMaintenance
import org.yapyap.crypto.e2ee.maintenance.maintainPeerSessions
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.DefaultCryptoSessionStore
import org.yapyap.crypto.store.DefaultOneTimePreKeyStore
import org.yapyap.crypto.store.DefaultPeerOneTimePreKeyStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.OneTimePreKeyId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds

/**
 * Devices that hold crypto sessions with each other: each has the app's real session and prekey stores over its own
 * database and keyring, and knows its peers through [FakeIdentities]. All share [clock]. Close it from an `@AfterTest`.
 *
 * [inMemoryStores] swaps the database for the in-memory stores, for a test of so many messages that SQL takes most of
 * its time. What a test reads out of the database is not there then.
 */
internal class CryptoPeers(
    val crypto: CryptoProvider = DefaultCryptoProvider(),
    val clock: FakeClock = FakeClock(epochSeconds(0)),
    private val config: CryptoSessionConfig = CryptoSessionConfig(),
    private val inMemoryStores: Boolean = false,
) : AutoCloseable {
    private val open = mutableListOf<TestStores>()

    suspend fun identity(label: String): TestPeerIdentity = buildTestPeerIdentity(crypto, label)

    /**
     * The device with [keys] that knows [peers]. [alsoHolds] are signed prekeys it holds besides the one in [keys],
     * [config] replaces the one all devices share, and [oneTimePreKeys] wraps its prekey store.
     */
    suspend fun device(
        keys: TestPeerIdentity,
        vararg peers: TestPeerIdentity,
        alsoHolds: List<LocalSignedPreKey> = emptyList(),
        config: CryptoSessionConfig = this.config,
        oneTimePreKeys: (OneTimePreKeyStore) -> OneTimePreKeyStore = { it },
    ): CryptoDevice {
        val stores = TestStores(clock).also { open += it }
        seedLocalAccountAndDevice(stores.database, FixtureAccountId, keys.device.deviceId)
        val identities = FakeIdentities(
            localDeviceId = keys.device.deviceId,
            local = keys,
            peers = peers.toList(),
            crypto = crypto,
        )
        identities.retiredSignedPreKeys += alsoHolds
        val keyStore = InMemoryKeyStore()
        val sessionStores = if (inMemoryStores) inMemory() else real(stores, keyStore)
        val device = CryptoDevice(
            crypto,
            clock,
            config,
            keys,
            identities,
            stores,
            keyStore,
            sessionStores.sessions,
            oneTimePreKeys(sessionStores.oneTimePreKeys),
            sessionStores.peerOneTimePreKeys,
        )
        peers.forEach { device.addPeerRow(it.device.deviceId) }
        return device
    }

    /** Two devices, "alice" and "bob", that know each other. */
    suspend fun pair(config: CryptoSessionConfig = this.config): Pair<CryptoDevice, CryptoDevice> {
        val alice = identity("alice")
        val bob = identity("bob")
        return device(alice, bob, config = config) to device(bob, alice, config = config)
    }

    private class SessionStores(
        val sessions: CryptoSessionStore,
        val oneTimePreKeys: OneTimePreKeyStore,
        val peerOneTimePreKeys: PeerOneTimePreKeyStore,
    )

    private fun real(stores: TestStores, keyStore: InMemoryKeyStore) = SessionStores(
        DefaultCryptoSessionStore(stores.database, Dispatchers.Unconfined),
        DefaultOneTimePreKeyStore(stores.database, keyStore, crypto, clock, Dispatchers.Unconfined),
        DefaultPeerOneTimePreKeyStore(stores.database, clock, Dispatchers.Unconfined),
    )

    private fun inMemory(): SessionStores {
        val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
        return SessionStores(
            MapBackedCryptoSessionStore(oneTimePreKeys),
            oneTimePreKeys,
            InMemoryPeerOneTimePreKeyStore(),
        )
    }

    override fun close() {
        open.forEach { it.close() }
        open.clear()
    }
}

/** One device's crypto stack, with what a test reads out of its stores. */
internal class CryptoDevice(
    private val crypto: CryptoProvider,
    private val clock: FakeClock,
    private val config: CryptoSessionConfig,
    val keys: TestPeerIdentity,
    val identities: FakeIdentities,
    private val stores: TestStores,
    private val keyStore: InMemoryKeyStore,
    sessionStore: CryptoSessionStore,
    val oneTimePreKeys: OneTimePreKeyStore,
    peerOneTimePreKeyStore: PeerOneTimePreKeyStore,
) {
    val id: PeerId get() = keys.device.deviceId
    val store = CountingSessionStore(sessionStore)
    val peerOneTimePreKeys = CountingPeerOneTimePreKeyStore(peerOneTimePreKeyStore)
    val peerLocks = CryptoPeerLocks()
    val manager = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = store,
        localIdentity = identities,
        localKeys = identities,
        peerKeys = identities,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        clock = clock,
        sessionConfig = MutableStateFlow(config),
        cryptoLimits = testCryptoLimits(),
        peerLocks = peerLocks,
    )

    suspend fun send(to: PeerId, bytes: ByteArray): ByteArray = manager.encryptMessage(to, bytes)

    suspend fun send(to: CryptoDevice, text: String = "m"): ByteArray = send(to.id, text.encodeToByteArray())

    suspend fun receive(from: PeerId, frame: ByteArray): ByteArray = manager.decryptMessage(from, frame)

    suspend fun receive(from: CryptoDevice, frame: ByteArray): ByteArray = receive(from.id, frame)

    suspend fun sessions(peer: CryptoDevice): List<CryptoSessionRecord> = store.loadSessions(peer.id)

    suspend fun session(peer: CryptoDevice, generation: Int): CryptoSessionRecord =
        sessions(peer).single { it.meta.sessionGeneration == generation }

    suspend fun canonical(peer: CryptoDevice): CryptoSessionRecord? = store.loadActiveCanonical(peer.id)

    suspend fun supersede(peer: CryptoDevice, role: SessionRole, generation: Int, at: Long = 1) =
        store.markSuperseded(peer.id, role, generation, epochSeconds(at))

    /** The rows a peer needs in this device's database before anything about it can be stored. */
    suspend fun addPeerRow(peer: PeerId) = seedPeerDevice(stores.database, FixtureAccountId, peer)

    /** Drops everything stored about [peer]: the sessions, its one-time prekey and ours for it. */
    suspend fun forget(peer: CryptoDevice) {
        store.deletePeer(peer.id)
        oneTimePreKeys.forgetPeer(peer.id)
        peerOneTimePreKeys.forget(peer.id)
    }

    suspend fun ban(peer: PeerId) = stores.identity.tombstoneDevice(peer)

    /** The housekeeping of one peer's sessions, as of [clock]. */
    suspend fun maintain(peer: CryptoDevice) =
        maintainPeerSessions(store, config, peer.id, clock.now())

    /** The whole housekeeping run. */
    suspend fun maintain() = CryptoMaintenance(
        sessionStore = store,
        peerDirectory = stores.identity,
        signedPreKeyRotation = RecordingSignedPreKeyRotation(),
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        sessionConfig = MutableStateFlow(config),
        peerLocks = peerLocks,
        clock = clock,
    ).run()

    /** The status of this device's own one-time prekey [id], or null when there is no such row. */
    fun statusOf(id: OneTimePreKeyId): OpkStatus? =
        stores.database.cryptoQueries.selectOneTimePreKeyById(id).executeAsOneOrNull()?.status

    fun reservedFor(peer: PeerId): OneTimePreKeyId? =
        stores.database.cryptoQueries.selectReservedOneTimePreKeyForPeer(peer).executeAsOneOrNull()?.opk_id

    suspend fun holdsPrivateKey(id: OneTimePreKeyId): Boolean =
        keyStore.getKey(KeySlot.OneTimePreKeyPrivate(id)) != null

    /** Drops this device's own one-time prekey, as if the reservation never existed. */
    suspend fun loseOneTimePreKey(id: OneTimePreKeyId) {
        keyStore.deleteKey(KeySlot.OneTimePreKeyPrivate(id))
        stores.database.cryptoQueries.deleteOneTimePreKey(id)
    }

    /** The offer of [peer] that the next handshake to it would use, without taking it. */
    fun offerFrom(peer: PeerId): OpkOffer? =
        stores.database.cryptoQueries.selectPeerOneTimePreKey(peer).executeAsOneOrNull()
            ?.takeIf { !it.taken }
            ?.let { OpkOffer(it.opk_id, it.public_key) }
}

/** The real session store, counting reads for tests of paths that must not read. */
internal class CountingSessionStore(private val real: CryptoSessionStore) : CryptoSessionStore by real {
    var loadCount = 0
        private set

    override suspend fun loadActiveCanonical(peerDeviceId: PeerId): CryptoSessionRecord? {
        loadCount++
        return real.loadActiveCanonical(peerDeviceId)
    }

    override suspend fun loadSessions(peerDeviceId: PeerId): List<CryptoSessionRecord> {
        loadCount++
        return real.loadSessions(peerDeviceId)
    }
}

/** The real offer store, counting writes. */
internal class CountingPeerOneTimePreKeyStore(private val real: PeerOneTimePreKeyStore) :
    PeerOneTimePreKeyStore by real {
    var storeCount = 0
        private set

    override suspend fun store(peerDeviceId: PeerId, offer: OpkOffer) {
        storeCount++
        real.store(peerDeviceId, offer)
    }
}
