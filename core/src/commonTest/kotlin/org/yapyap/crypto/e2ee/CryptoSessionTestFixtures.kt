package org.yapyap.crypto.e2ee

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.crypto.e2ee.maintenance.CryptoMaintenance
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.CryptoLimits
import org.yapyap.crypto.e2ee.session.CryptoWireCodec
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeyDirectory
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.identity.SignedPreKeyRotation
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.PeerOneTimePreKeyStore
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRouteStore
import org.yapyap.routing.router.TransportLimits
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.wiring.MessageLimits
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceRole

internal data class TestPeerIdentity(
    val device: DeviceIdentity,
    val signingPrivateKey: SigningPrivateKey,
    val encryptionPrivateKey: EncryptionPrivateKey,
    val signedPreKey: LocalSignedPreKey,
)

internal class TestIdentityResolver(
    private val local: TestPeerIdentity,
    peers: Map<PeerId, TestPeerIdentity>,
    private val cryptoProvider: CryptoProvider = DefaultCryptoProvider(),
    private val retiredLocalSignedPreKeys: List<LocalSignedPreKey> = emptyList(),
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    private val peers = peers.toMutableMap()

    /** The peer's record as the chain now shows it, e.g. after it rotated its signed prekey. */
    fun replacePeer(peer: TestPeerIdentity) {
        peers[peer.device.deviceId] = peer
    }

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = local.device

    override suspend fun getLocalAccountIdentity(): AccountIdentity =
        error("not used in crypto session tests")

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? = IdentityStatus.ACTIVE

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        error("not used in crypto session tests")

    suspend fun isLocalAccountAdmin(): Boolean =
        error("not used in crypto session tests")

    suspend fun isLocalAccountOwner(): Boolean =
        error("not used in crypto session tests")

    override suspend fun localDeviceSigningKey(): SigningPrivateKey = local.signingPrivateKey

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = local.encryptionPrivateKey

    override suspend fun localAccountSigningKey(): SigningPrivateKey =
        error("not used in crypto session tests")

    override suspend fun getLocalDeviceId(): PeerId = local.device.deviceId
    override suspend fun getLocalAccountId(): AccountId = error("not used in crypto session tests")

    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity =
        peers[deviceId]?.device ?: error("Missing peer identity record for deviceId=$deviceId")

    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? =
        TorEndpoint(onionAddress = "peer.onion", port = 80)

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        error("not used in crypto session tests")

    suspend fun getAllPeers(): List<PeerId> = peers.keys.toList()

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        error("not used in crypto session tests")

    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) =
        error("not used in crypto session tests")

    override suspend fun resolvePeerPreKeyBundle(
        deviceId: PeerId): PeerPreKeyBundle {
        val device = resolvePeerIdentity(deviceId)
        val signedPreKey = device.signedPreKey
            ?: error("Missing signed prekey on roster for deviceId=$deviceId")
        require(
            cryptoProvider.verifyDetached(
                device.signingKey,
                signedPreKey.publicKey.bytes,
                signedPreKey.signature
            )
        ) {
            "failed to verify signed prekey signature"
        }
        return PeerPreKeyBundle(identityKey = device.encryptionKey, signedPreKey = signedPreKey)
    }

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        peers[deviceId]?.device?.signedPreKey?.id

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? =
        (listOf(local.signedPreKey) + retiredLocalSignedPreKeys).firstOrNull { it.id == id }

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }


    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = null
    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = emptyList()
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = null
}

/** [peer] with a freshly generated signed prekey (same device keys), as after an SPK rotation. */
internal suspend fun rotateTestPeerSignedPreKey(
    crypto: CryptoProvider,
    peer: TestPeerIdentity,
    label: String,
): TestPeerIdentity {
    val spk = crypto.generateEncryptionKeyPair()
    val signedPreKey = SignedPreKey(
        id = SignedPreKeyId("spk-$label"),
        deviceId = peer.device.deviceId,
        publicKey = spk.publicKey,
        signature = crypto.signDetached(peer.signingPrivateKey, spk.publicKey.bytes),
    )
    return peer.copy(
        device = peer.device.copy(signedPreKey = signedPreKey),
        signedPreKey = LocalSignedPreKey(signedPreKey, spk.privateKey),
    )
}

internal suspend fun buildTestPeerIdentity(
    crypto: CryptoProvider,
    label: String,
): TestPeerIdentity {
    val signing = crypto.generateSigningKeyPair()
    val encryption = crypto.generateEncryptionKeyPair()
    val spk = crypto.generateEncryptionKeyPair()
    val deviceId = crypto.peerIdFromPublicKey(signing.publicKey)
    val spkId = SignedPreKeyId("spk-$label")
    val spkSignature = crypto.signDetached(signing.privateKey, spk.publicKey.bytes)
    val signedPreKey =
        SignedPreKey(id = spkId, deviceId = deviceId, publicKey = spk.publicKey, signature = spkSignature)
    return TestPeerIdentity(
        signingPrivateKey = signing.privateKey,
        device = DeviceIdentity(
            deviceId = deviceId,
            signingKey = signing.publicKey,
            encryptionKey = encryption.publicKey,
            signedPreKey = signedPreKey,
        ),
        encryptionPrivateKey = encryption.privateKey,
        signedPreKey = LocalSignedPreKey(signedPreKey, spk.privateKey),
    )
}

internal fun managerForPeer(
    crypto: CryptoProvider,
    local: TestPeerIdentity,
    peer: TestPeerIdentity,
    sessionStore: CryptoSessionStore,
    sessionConfig: CryptoSessionConfig = CryptoSessionConfig(),
    clock: FakeClock = FakeClock(epochSeconds(0)),
    cryptoLimits: CryptoLimits = testCryptoLimits(),
    oneTimePreKeys: OneTimePreKeyStore = InMemoryOneTimePreKeyStore(crypto),
    peerOneTimePreKeys: PeerOneTimePreKeyStore = InMemoryPeerOneTimePreKeyStore(),
): DefaultCryptoSessionManager {
    val identity = TestIdentityResolver(
        local = local,
        peers = mapOf(peer.device.deviceId to peer),
    )
    return DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = sessionStore,
        localIdentity = identity,
        localKeys = identity,
        peerKeys = identity,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        clock = clock,
        sessionConfig = MutableStateFlow(sessionConfig),
        cryptoLimits = cryptoLimits,
        peerLocks = CryptoPeerLocks(),
    )
}

/** Legacy-equivalent capacity limits for tests (matches the pre-config crypto constants). */
internal fun testCryptoLimits() = CryptoLimits(
    maxSessionWireFrameBytes = 4 * 1024 * 1024,
    maxInnerPlaintextBytes = 256 * 1024,
    maxRatchetBodyBytes = 256 * 1024,
)

internal fun testCryptoWireCodec() = CryptoWireCodec(testCryptoLimits())

internal fun testTransportLimits() = TransportLimits(
    torMaxPayloadBytes = 4 * 1024 * 1024,
    webRtcMaxPayloadBytes = 1024 * 1024,
)

internal fun testMessageLimits() = MessageLimits.from(testTransportLimits())

/** [PeerKeyDirectory] that only answers device status: [statuses], else `ACTIVE`; holds no keys. */
internal class FakePeerKeyDirectory(
    private val statuses: Map<PeerId, IdentityStatus> = emptyMap(),
) : PeerKeyDirectory {
    override suspend fun getDeviceIdentity(deviceId: PeerId): DeviceIdentity? = null

    override suspend fun getSignedPreKey(id: SignedPreKeyId): SignedPreKey? = null

    override suspend fun getActiveSignedPreKeyForDevice(deviceId: PeerId): SignedPreKey? = null

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? = null

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? =
        statuses[deviceId] ?: IdentityStatus.ACTIVE
}

internal fun cryptoHousekeepingFor(
    sessionStore: CryptoSessionStore,
    sessionConfig: CryptoSessionConfig = CryptoSessionConfig(),
    clock: FakeClock = FakeClock(epochSeconds(0)),
    peerDirectory: PeerKeyDirectory = FakePeerKeyDirectory(),
    signedPreKeyRotation: SignedPreKeyRotation = RecordingSignedPreKeyRotation(),
    oneTimePreKeys: OneTimePreKeyStore = InMemoryOneTimePreKeyStore(DefaultCryptoProvider()),
    peerOneTimePreKeys: PeerOneTimePreKeyStore = InMemoryPeerOneTimePreKeyStore(),
    peerLocks: CryptoPeerLocks = CryptoPeerLocks(),
): CryptoMaintenance =
    CryptoMaintenance(
        sessionStore = sessionStore,
        peerDirectory = peerDirectory,
        signedPreKeyRotation = signedPreKeyRotation,
        oneTimePreKeys = oneTimePreKeys,
        peerOneTimePreKeys = peerOneTimePreKeys,
        sessionConfig = MutableStateFlow(sessionConfig),
        peerLocks = peerLocks,
        clock = clock,
    )

/** [SignedPreKeyRotation] that returns [due] and records what the caller reported. */
internal class RecordingSignedPreKeyRotation(
    var due: SignedPreKey? = null,
) : SignedPreKeyRotation {
    val published = mutableListOf<SignedPreKeyId>()
    var pruneCalls = 0
        private set

    override suspend fun dueForPublication(): SignedPreKey? = due

    override suspend fun markPublished(id: SignedPreKeyId) {
        published += id
    }

    override suspend fun pruneRetired() {
        pruneCalls++
    }
}
