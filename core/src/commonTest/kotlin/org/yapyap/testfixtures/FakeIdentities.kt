package org.yapyap.testfixtures

import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.e2ee.TestPeerIdentity
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.DeviceRouteStore

/**
 * The identity world one device sees: itself, its account, and every other device it knows. One double for all five
 * identity ports; a test fills in what it needs, before or while the code under test runs.
 *
 * What is not set answers as an unknown device would. A key that is asked for and not set fails, naming what is missing.
 */
@OptIn(InternalCoroutinesApi::class)
internal class FakeIdentities(
    val localDeviceId: PeerId = PeerId("local-device"),
    var localAccountId: AccountId = AccountId("local-account"),
    /** Each account's devices. The local device is listed only where a test wants it to be. */
    devices: Map<AccountId, List<PeerId>> = emptyMap(),
    /** The local device's keys and record, where the code under test signs or opens something. */
    private val local: TestPeerIdentity? = null,
    /** The keys and records of other devices. */
    peers: Collection<TestPeerIdentity> = emptyList(),
    torEndpoints: Map<PeerId, TorEndpoint> = emptyMap(),
    private val crypto: CryptoProvider = DefaultCryptoProvider(),
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    private val lock = SynchronizedObject()
    private val devicesByAccount = devices.toMutableMap()
    private val records = peers.associateTo(mutableMapOf()) { it.device.deviceId to it.device }
    private val torByDevice = torEndpoints.toMutableMap()
    private val torUpdateLog = mutableListOf<Pair<PeerId, TorEndpoint>>()

    /** Statuses other than the default: ACTIVE for a known device, [unknownDeviceStatus] for any other. */
    val deviceStatuses = mutableMapOf<PeerId, IdentityStatus>()
    var unknownDeviceStatus: IdentityStatus? = null
    val accountStatuses = mutableMapOf<AccountId, IdentityStatus>()
    val relayDevices = mutableSetOf<PeerId>()
    val deviceTypes = mutableMapOf<PeerId, DeviceType>()
    val pushTargets = mutableMapOf<PeerId, PushTarget>()

    /** The devices that offer each Firebase project. */
    val fcmProviders = mutableMapOf<String, List<PeerId>>()

    /** Signed prekeys the local device rotated away from and still holds. */
    val retiredSignedPreKeys = mutableListOf<LocalSignedPreKey>()

    /** Every endpoint written through [upsertPeerTorEndpoint], in order. */
    val torUpdates: List<Pair<PeerId, TorEndpoint>> get() = synchronized(lock) { torUpdateLog.toList() }

    /** Every endpoint known right now. */
    val knownTorEndpoints: Map<PeerId, TorEndpoint> get() = synchronized(lock) { torByDevice.toMap() }

    fun setDevices(account: AccountId, devices: List<PeerId>) = synchronized(lock) { devicesByAccount[account] = devices }

    /** The device's record as the chain now shows it, e.g. after it rotated its signed prekey. */
    fun setRecord(device: DeviceIdentity) = synchronized(lock) { records[device.deviceId] = device }

    fun setTorEndpoint(device: PeerId, endpoint: TorEndpoint?) = synchronized(lock) {
        if (endpoint == null) torByDevice -= device else torByDevice[device] = endpoint
    }

    private fun allDevices(): Set<PeerId> =
        synchronized(lock) { devicesByAccount.values.flatten().toSet() + records.keys }

    private fun requireLocal(): TestPeerIdentity =
        local ?: error("FakeIdentities: this test gave the local device no keys (pass `local`)")

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity =
        local?.device ?: DeviceIdentity(localDeviceId, SigningPublicKey(byteArrayOf(1)), EncryptionPublicKey(byteArrayOf(2)))

    override suspend fun getLocalAccountIdentity(): AccountIdentity = AccountIdentity(localAccountId, localAccountId.id)
    override suspend fun getLocalDeviceId(): PeerId = localDeviceId
    override suspend fun getLocalAccountId(): AccountId = localAccountId

    override suspend fun localDeviceSigningKey(): SigningPrivateKey = requireLocal().signingPrivateKey
    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = requireLocal().encryptionPrivateKey
    override suspend fun localAccountSigningKey(): SigningPrivateKey =
        error("FakeIdentities: no account signing key; a test of it uses the real identity store")

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? =
        (listOf(requireLocal().signedPreKey) + retiredSignedPreKeys).firstOrNull { it.id == id }

    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity =
        synchronized(lock) { records[deviceId] } ?: throw CryptoException.MissingDeviceRecord(deviceId.id)

    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle {
        val device = resolvePeerIdentity(deviceId)
        val spk = device.signedPreKey ?: error("FakeIdentities: $deviceId has no signed prekey")
        require(crypto.verifyDetached(device.signingKey, spk.publicKey.bytes, spk.signature)) {
            "failed to verify signed prekey signature"
        }
        return PeerPreKeyBundle(identityKey = device.encryptionKey, signedPreKey = spk)
    }

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        synchronized(lock) { records[deviceId] }?.signedPreKey?.id

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        synchronized(lock) { devicesByAccount.entries.firstOrNull { deviceId in it.value }?.key }

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        synchronized(lock) { devicesByAccount[accountId].orEmpty() }.filter { isIn(audience, it) }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        allDevices().filter { isIn(audience, it) && getDeviceStatus(it) != IdentityStatus.BANNED }

    private fun isIn(audience: Audience, device: PeerId) = audience == Audience.EVERYONE || device !in relayDevices

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole =
        if (deviceId in relayDevices) DeviceRole.RELAY else DeviceRole.USER

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? = deviceStatuses[deviceId]
        ?: if (deviceId == localDeviceId || deviceId in allDevices()) IdentityStatus.ACTIVE else unknownDeviceStatus

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? = accountStatuses[accountId]
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = deviceTypes[deviceId]
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = pushTargets[deviceId]

    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = when (target) {
        is PushTarget.Fcm -> fcmProviders[target.projectId].orEmpty()
        is PushTarget.UnifiedPush, is PushTarget.Alert ->
            deviceTypes.filterValues { it == DeviceType.DESKTOP || it == DeviceType.HEADLESS }.keys.toList()

        is PushTarget.Unknown -> emptyList()
    }

    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? = knownTorEndpoints[deviceId]
    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) = synchronized(lock) {
        torUpdateLog += deviceId to torEndpoint
        torByDevice[deviceId] = torEndpoint
    }
}
