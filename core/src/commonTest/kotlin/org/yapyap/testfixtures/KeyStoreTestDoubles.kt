package org.yapyap.testfixtures

import org.yapyap.crypto.identity.DefaultLocalIdentity
import org.yapyap.crypto.identity.DefaultLocalKeys
import org.yapyap.crypto.identity.DefaultPeerKeys
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.crypto.identity.StoredSignedPreKey
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.KeyLookup
import org.yapyap.crypto.store.KeyStore
import org.yapyap.orchestrator.identity.Account
import org.yapyap.orchestrator.identity.AccountDevice
import org.yapyap.orchestrator.identity.IdentityStore
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceRole
import kotlin.time.Clock
import kotlin.time.Instant

/** In-memory [KeyStore] for unit tests. */
internal class InMemoryKeyStore : KeyStore {
    private val keys = mutableMapOf<KeySlot, ByteArray>()

    /** Simulates a locked or unreachable keyring: reads miss as [KeyLookup.Unavailable] and deletes fail. */
    var unavailable: Boolean = false

    /** Simulates a keyring that answers reads but refuses deletes. */
    var failDeletes: Boolean = false

    override suspend fun putKey(slot: KeySlot, key: ByteArray) {
        keys[slot] = key.copyOf()
    }

    override suspend fun getKey(slot: KeySlot): ByteArray? =
        if (unavailable) null else keys[slot]?.copyOf()

    override suspend fun lookupKey(slot: KeySlot): KeyLookup {
        if (unavailable) return KeyLookup.Unavailable
        return keys[slot]?.let { KeyLookup.Found(it.copyOf()) } ?: KeyLookup.Absent
    }

    override suspend fun deleteKey(slot: KeySlot): Boolean {
        if (unavailable || failDeletes) return false
        keys.remove(slot)
        return true
    }

    override suspend fun deleteAll() {
        keys.clear()
    }
}

/**
 * Minimal in-memory [IdentityStore] backing store for identity contract tests.
 */
internal class InMemoryIdentityStore(
    private val defaultLocalTor: TorEndpoint = TorEndpoint(onionAddress = "unknown.onion", port = 80),
    private val defaultLocalDeviceType: DeviceType = DeviceType.DESKTOP,
    private val clock: Clock = Clock.System,
) : IdentityStore {

    val accounts = mutableMapOf<String, AccountIdentity>()
    val devices = mutableMapOf<String, DeviceIdentity>()
    val identityStatuses = mutableMapOf<String, IdentityStatus>()
    val accountRoles = mutableMapOf<String, AccountRole>()
    val deviceStatuses = mutableMapOf<String, IdentityStatus>()
    val provisionalDevices = mutableSetOf<String>()
    val provisionalAccounts = mutableSetOf<String>()
    var localDevice: DeviceIdentity? = null
    var localAccount: AccountIdentity? = null
    var localRole: AccountRole = AccountRole.MEMBER
    private val signedPreKeys = mutableMapOf<SignedPreKeyId, StoredSignedPreKey>()
    private val deviceToAccount = mutableMapOf<String, String>()
    private val peersForAccount = mutableMapOf<String, MutableSet<String>>()
    private val torForDevice = mutableMapOf<String, TorEndpoint>()
    private val deviceTypes = mutableMapOf<String, DeviceType>()
    val deviceServices: MutableMap<PeerId, List<DeviceService>> = mutableMapOf()
    private val pushTargets = mutableMapOf<String, PushTarget>()

    override suspend fun getAccountIdentity(accountId: AccountId): AccountIdentity? =
        accounts[accountId.id]

    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        identityStatuses[accountId.id]

    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? =
        deviceStatuses[deviceId.id]

    override suspend fun upsertChainAccount(
        accountId: AccountId,
        accountSigningPublicKey: SigningPublicKey?,
        role: AccountRole,
        status: IdentityStatus,
        displayName: String,
    ) {
        val key = accountSigningPublicKey ?: accounts[accountId.id]?.signingKey
        accounts[accountId.id] = AccountIdentity(accountId, displayName, key)
        identityStatuses[accountId.id] = status
        accountRoles[accountId.id] = role
        provisionalAccounts.remove(accountId.id)
        if (localAccount?.accountId == accountId) localRole = role
    }

    override suspend fun upsertChainDevice(
        deviceId: PeerId,
        accountId: AccountId,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        signingPublicKey: SigningPublicKey,
        encryptionPublicKey: EncryptionPublicKey,
        status: IdentityStatus,
    ) {
        val existing = devices[deviceId.id]
        val confirmed = existing != null && deviceId.id !in provisionalDevices
        if (!confirmed) torForDevice[deviceId.id] = torEndpoint
        val merged = DeviceIdentity(
            deviceId = deviceId,
            signingKey = signingPublicKey,
            encryptionKey = encryptionPublicKey,
            signedPreKey = existing?.signedPreKey,
        )
        devices[deviceId.id] = merged
        deviceStatuses[deviceId.id] = status
        deviceTypes[deviceId.id] = deviceType
        provisionalDevices.remove(deviceId.id)
        deviceToAccount[deviceId.id] = accountId.id
        peersForAccount.getOrPut(accountId.id) { mutableSetOf() }.add(deviceId.id)
        if (localDevice?.deviceId == deviceId) {
            localDevice = merged
            rebindLocalAccount(accountId)
        }
    }

    override suspend fun rebindLocalAccountToLocalDevice(): AccountId? {
        val device = localDevice ?: return null
        if (device.deviceId.id in provisionalDevices) return null
        val accountId = deviceToAccount[device.deviceId.id]?.let { AccountId(it) } ?: return null
        return rebindLocalAccount(accountId)
    }

    /** Mirrors the SQLDelight rebind: the confirmed local device's account becomes local; the stand-in goes. */
    private fun rebindLocalAccount(accountId: AccountId): AccountId? {
        val previous = localAccount?.accountId
        if (previous == accountId) return null
        val record = accounts[accountId.id] ?: return null
        localAccount = record
        localRole = accountRoles[accountId.id] ?: AccountRole.MEMBER
        if (previous != null && deviceToAccount.values.none { it == previous.id }) {
            accounts.remove(previous.id)
            accountRoles.remove(previous.id)
            identityStatuses.remove(previous.id)
            provisionalAccounts.remove(previous.id)
        }
        return previous
    }

    override suspend fun tombstoneAccount(accountId: AccountId) {
        if (!accounts.containsKey(accountId.id)) return
        identityStatuses[accountId.id] = IdentityStatus.BANNED
        accountRoles[accountId.id] = AccountRole.MEMBER
        if (localAccount?.accountId == accountId) localRole = AccountRole.MEMBER
        provisionalAccounts.remove(accountId.id)
    }

    override suspend fun tombstoneDevice(deviceId: PeerId) {
        if (!devices.containsKey(deviceId.id)) return
        deviceStatuses[deviceId.id] = IdentityStatus.BANNED
        provisionalDevices.remove(deviceId.id)
        deviceServices.remove(deviceId)
        pushTargets.remove(deviceId.id)
    }

    override suspend fun setDevicePushTarget(deviceId: PeerId, target: PushTarget?) {
        require(target !is PushTarget.Unknown) { "a push target of an unknown kind is not committed" }
        if (!devices.containsKey(deviceId.id)) return
        if (target == null) pushTargets.remove(deviceId.id) else pushTargets[deviceId.id] = target
    }

    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = pushTargets[deviceId.id]

    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = when (target) {
        is PushTarget.Fcm -> getActiveDeviceServices()
            .filterValues { DeviceService.pushGatewayIn(it)?.fcm?.projectId == target.projectId }.keys.toList()

        is PushTarget.UnifiedPush, is PushTarget.Alert, is PushTarget.Unknown -> emptyList()
    }

    override suspend fun getDeviceIdentity(deviceId: PeerId): DeviceIdentity? =
        devices[deviceId.id]?.let { device ->
            val activeSpk = getActiveSignedPreKeyForDevice(deviceId) ?: device.signedPreKey
            if (activeSpk == device.signedPreKey) device else device.copy(signedPreKey = activeSpk)
        }

    override suspend fun insertLocalDevice(
        accountId: AccountId,
        identity: DeviceIdentity,
        provisional: Boolean,
    ) {
        devices[identity.deviceId.id] = identity
        deviceStatuses[identity.deviceId.id] = IdentityStatus.ACTIVE
        deviceTypes[identity.deviceId.id] = defaultLocalDeviceType
        if (provisional) provisionalDevices.add(identity.deviceId.id) else provisionalDevices.remove(identity.deviceId.id)
        localDevice = identity
        deviceToAccount[identity.deviceId.id] = accountId.id
        peersForAccount.getOrPut(accountId.id) { mutableSetOf() }.add(identity.deviceId.id)
        torForDevice[identity.deviceId.id] = defaultLocalTor
        identity.signedPreKey?.let { spk -> activateSignedPreKey(spk, isLocal = true) }
    }

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity? = localDevice
    override suspend fun getLocalAccountIdentity(): AccountIdentity? = localAccount

    fun clearLocalDeviceRecord() {
        localDevice = null
    }

    override suspend fun insertPeerDevice(
        accountId: AccountId,
        deviceType: DeviceType,
        identity: DeviceIdentity,
        torEndpoint: TorEndpoint,
        provisional: Boolean,
    ) {
        devices[identity.deviceId.id] = identity
        deviceStatuses[identity.deviceId.id] = IdentityStatus.ACTIVE
        deviceTypes[identity.deviceId.id] = deviceType
        if (provisional) provisionalDevices.add(identity.deviceId.id) else provisionalDevices.remove(identity.deviceId.id)
        deviceToAccount[identity.deviceId.id] = accountId.id
        peersForAccount.getOrPut(accountId.id) { mutableSetOf() }.add(identity.deviceId.id)
        torForDevice[identity.deviceId.id] = torEndpoint
        identity.signedPreKey?.let { spk -> activateSignedPreKey(spk, isLocal = false) }
    }

    override suspend fun insertLocalAccount(
        identity: AccountIdentity,
        role: AccountRole,
        provisional: Boolean,
    ) {
        localAccount = identity
        localRole = role
        accounts[identity.accountId.id] = identity
        accountRoles[identity.accountId.id] = role
        // Mirrors the SQLDelight putAccount, which hardcodes ACTIVE.
        identityStatuses[identity.accountId.id] = IdentityStatus.ACTIVE
        if (provisional) provisionalAccounts.add(identity.accountId.id) else provisionalAccounts.remove(identity.accountId.id)
    }

    override suspend fun isLocalAccountAdmin(): Boolean = localRole.isAdmin

    override suspend fun isLocalAccountOwner(): Boolean = localRole == AccountRole.OWNER

    override suspend fun isAccountAdmin(accountId: AccountId): Boolean =
        accountRoles[accountId.id]?.isAdmin ?: false

    override suspend fun isAccountOwner(accountId: AccountId): Boolean =
        accountRoles[accountId.id] == AccountRole.OWNER

    override suspend fun getOwnerAccountId(): AccountId? =
        accountRoles.entries.firstOrNull { it.value == AccountRole.OWNER }?.let { AccountId(it.key) }

    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = torForDevice[deviceId.id]

    override suspend fun insertPeerAccount(
        identity: AccountIdentity,
        role: AccountRole,
        status: IdentityStatus,
        displayName: String,
        provisional: Boolean,
    ) {
        accounts[identity.accountId.id] = identity
        identityStatuses[identity.accountId.id] = status
        accountRoles[identity.accountId.id] = role
        if (provisional) provisionalAccounts.add(identity.accountId.id) else provisionalAccounts.remove(identity.accountId.id)
    }

    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> =
        peersForAccount[accountId.id]?.map { PeerId(it) }?.sortedBy { it.id }.orEmpty()
            .filter { audience == Audience.EVERYONE || deviceTypes[it.id] != DeviceType.HEADLESS }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }.distinct()

    override suspend fun getAllDeviceIds(): List<PeerId> =
        devices.keys.map { PeerId(it) }.sortedBy { it.id }

    override suspend fun replaceDeviceServices(deviceId: PeerId, services: List<DeviceService>) {
        if (services.isEmpty()) deviceServices.remove(deviceId) else deviceServices[deviceId] = services
    }

    override suspend fun getDeviceServices(deviceId: PeerId): List<DeviceService> =
        deviceServices[deviceId].orEmpty()

    /** Mirrors the SQLDelight selectActiveDeviceServices: only confirmed devices of active accounts. */
    override suspend fun getActiveDeviceServices(): Map<PeerId, List<DeviceService>> =
        deviceServices.filter { (deviceId, _) ->
            val accountId = deviceToAccount[deviceId.id]
            deviceStatuses[deviceId.id] == IdentityStatus.ACTIVE &&
                deviceId.id !in provisionalDevices &&
                accountId != null &&
                identityStatuses[accountId] == IdentityStatus.ACTIVE
        }

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllDeviceIds().filter {
            getDeviceStatus(it) != IdentityStatus.BANNED &&
                (audience == Audience.EVERYONE || deviceTypes[it.id] != DeviceType.HEADLESS)
        }

    override suspend fun getAllAccountIds(): Set<AccountId> = accounts.keys.mapTo(LinkedHashSet()) { AccountId(it) }

    override suspend fun getAllAccounts(): List<Account> =
        accounts.keys.map { id ->
            Account(
                identity = accounts.getValue(id),
                role = accountRoles[id] ?: AccountRole.MEMBER,
                status = identityStatuses[id] ?: IdentityStatus.ACTIVE,
                isLocal = localAccount?.accountId?.id == id,
                devices = devices.keys.filter { deviceToAccount[it] == id }.map { deviceId ->
                    AccountDevice(
                        identity = devices.getValue(deviceId),
                        declaredEndpoint = torForDevice[deviceId] ?: defaultLocalTor,
                        deviceType = deviceTypes[deviceId] ?: defaultLocalDeviceType,
                        status = deviceStatuses[deviceId] ?: IdentityStatus.ACTIVE,
                        isLocal = localDevice?.deviceId?.id == deviceId,
                        provisional = provisionalDevices.contains(deviceId),
                    )
                },
            )
        }

    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = deviceTypes[deviceId.id]

    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole =
        if (deviceTypes[deviceId.id] == DeviceType.HEADLESS) DeviceRole.RELAY else DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        deviceToAccount[deviceId.id]?.let { AccountId(it) }

    override suspend fun getSignedPreKey(id: SignedPreKeyId): SignedPreKey? = signedPreKeys[id]?.preKey

    override suspend fun getSignedPreKeyIds(deviceId: PeerId): List<SignedPreKeyId> =
        signedPreKeys.values.filter { it.preKey.deviceId == deviceId }.map { it.preKey.id }.sortedBy { it.value }

    override suspend fun getActiveSignedPreKeyForDevice(deviceId: PeerId): SignedPreKey? =
        signedPreKeys.values.firstOrNull { it.preKey.deviceId == deviceId && it.status == SignedPreKeyStatus.ACTIVE }
            ?.preKey

    override suspend fun insertPendingSignedPreKey(spk: SignedPreKey, createdAt: Instant) {
        signedPreKeys[spk.id] = StoredSignedPreKey(
            preKey = spk,
            status = SignedPreKeyStatus.PENDING,
            createdAt = createdAt,
            activatedAt = null,
            retiredAt = null,
            publishedAt = null,
        )
    }

    override suspend fun getLocalSignedPreKeys(): List<StoredSignedPreKey> {
        val local = localDevice?.deviceId ?: return emptyList()
        return signedPreKeys.values.filter { it.preKey.deviceId == local }
    }

    override suspend fun markSignedPreKeyPublished(id: SignedPreKeyId, publishedAt: Instant) {
        val row = signedPreKeys[id] ?: return
        if (row.status == SignedPreKeyStatus.PENDING) signedPreKeys[id] = row.copy(publishedAt = publishedAt)
    }

    override suspend fun deleteLocalSignedPreKey(id: SignedPreKeyId) {
        signedPreKeys.remove(id)
    }

    override suspend fun setDeviceSignedPreKey(spk: SignedPreKey) {
        val existing = devices[spk.deviceId.id] ?: return
        val isLocal = localDevice?.deviceId == spk.deviceId
        if (!activateSignedPreKey(spk, isLocal)) return
        val updated = existing.copy(signedPreKey = spk)
        devices[spk.deviceId.id] = updated
        if (isLocal) localDevice = updated
    }

    /** Mirrors `DefaultIdentityStore`: a local device retires its old ACTIVE row, a peer keeps only its current one. */
    private fun activateSignedPreKey(spk: SignedPreKey, isLocal: Boolean): Boolean {
        val active = signedPreKeys.values.firstOrNull {
            it.preKey.deviceId == spk.deviceId && it.status == SignedPreKeyStatus.ACTIVE
        }
        if (active?.preKey?.id == spk.id) return false
        val now = clock.now()
        if (isLocal) {
            active?.let {
                signedPreKeys[it.preKey.id] = it.copy(status = SignedPreKeyStatus.RETIRED, retiredAt = now)
            }
            signedPreKeys[spk.id]?.let {
                signedPreKeys[spk.id] = it.copy(status = SignedPreKeyStatus.ACTIVE, activatedAt = now)
                return true
            }
        } else {
            signedPreKeys.values.removeAll { it.preKey.deviceId == spk.deviceId }
        }
        signedPreKeys[spk.id] = StoredSignedPreKey(
            preKey = spk,
            status = SignedPreKeyStatus.ACTIVE,
            createdAt = now,
            activatedAt = now,
            retiredAt = null,
            publishedAt = null,
        )
        return true
    }

    override suspend fun seedProvisionalPeerDevice(
        accountId: AccountId,
        deviceType: DeviceType,
        identity: DeviceIdentity,
        torEndpoint: TorEndpoint,
    ) {
        if (devices.containsKey(identity.deviceId.id)) return
        insertPeerDevice(accountId, deviceType, identity, torEndpoint)
        provisionalDevices.add(identity.deviceId.id)
    }

    override suspend fun seedProvisionalPeerAccount(
        identity: AccountIdentity,
        role: AccountRole,
        displayName: String,
    ) {
        if (accounts.containsKey(identity.accountId.id)) return
        insertPeerAccount(identity, role, IdentityStatus.ACTIVE, displayName, provisional = true)
        provisionalAccounts.add(identity.accountId.id)
    }

    override suspend fun isDeviceProvisional(deviceId: PeerId): Boolean =
        !devices.containsKey(deviceId.id) || provisionalDevices.contains(deviceId.id)
}

/** The crypto identity services as production wires them, over one store — for tests that exercise them together. */
internal class TestIdentityStack private constructor(
    localIdentity: LocalIdentity,
    localKeys: LocalKeys,
    peerKeys: PeerKeys,
) : LocalIdentity by localIdentity, LocalKeys by localKeys, PeerKeys by peerKeys {
    companion object {
        operator fun invoke(crypto: CryptoProvider, store: IdentityStore, keyStore: KeyStore): TestIdentityStack {
            val localIdentity = DefaultLocalIdentity(crypto, store, keyStore)
            return TestIdentityStack(
                localIdentity,
                DefaultLocalKeys(localIdentity, store, keyStore),
                DefaultPeerKeys(crypto, store),
            )
        }
    }
}
