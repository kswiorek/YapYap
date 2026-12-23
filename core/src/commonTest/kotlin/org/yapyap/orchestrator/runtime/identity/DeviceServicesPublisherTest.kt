package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.buildAttestedDeviceIdentity
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.orchestrator.identity.IdentityWriter
import org.yapyap.orchestrator.push.FakePushGatewayKeys
import org.yapyap.orchestrator.push.serviceAccount
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.InMemoryKeyStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Records each publish and commits it to [store] for [local], as the real projector's fold would. */
private class CommittingServicesProjector(
    private val store: IdentityWriter,
    private val local: () -> PeerId,
) : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    val changes = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 8)
    override val stateChanges: Flow<IdentityStateChange> = changes
    val published = mutableListOf<List<DeviceService>>()
    val broadcast = mutableListOf<List<DeviceService>>()

    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = error("not used")

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) = error("not used")
    override suspend fun publishOwnAccountDevice(invite: Invite) = error("not used")
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = error("not used")
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = error("not used")
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = error("not used")
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) =
        error("not used")

    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = error("not used")
    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) =
        error("not used")

    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = error("not used")
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = error("not used")
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) {
        published += services
        store.replaceDeviceServices(local(), services)
        changes.emit(IdentityStateChange.DeviceServicesChanged(local()))
        // As the real one: the broadcast comes after the change is announced, and takes time.
        delay(1.seconds)
        broadcast += services
    }

    override suspend fun publishSetPushTarget(target: PushTarget?) = error("not used")
    override suspend fun seedProvisionalMember(accountId: AccountId) = error("not used")
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = error("not used")
}

class DeviceServicesPublisherTest {

    private val crypto = DefaultCryptoProvider()
    private val account = AccountId("local-account")
    private val turn = DeviceService.IceServer(listOf("turn:relay.example:3478"), "user", "secret")
    private val pushGateway = DeviceService.PushGateway(FcmClientConfig("project", "1:2:android:3", "key", "2"))
    private val turnConfig = OrchestratorConfig(
        iceServerUrls = turn.urls,
        iceServerUsername = "user",
        iceServerCredential = "secret",
    )

    private inner class Rig(scope: TestScope, initial: OrchestratorConfig, val device: DeviceIdentity) {
        val store = InMemoryIdentityStore()
        val keyStore = InMemoryKeyStore()
        val config = MutableStateFlow(initial)
        val projector = CommittingServicesProjector(store) { device.deviceId }

        val publisher = DeviceServicesPublisher(config, projector, store, keyStore, FakePushGatewayKeys())

        init {
            publisher.start(scope.backgroundScope)
        }
    }

    @Test
    fun start_confirmedDeviceWithAConfiguredServer_publishesIt() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        runCurrent()

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.projector.published)
    }

    @Test
    fun start_provisionalDevice_waitsForItsConfirmation() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = true)
        runCurrent()
        assertTrue(rig.projector.published.isEmpty())

        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        runCurrent()

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.projector.published)
    }

    @Test
    fun identityChange_committedListUnchanged_doesNotRepublish() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        runCurrent()

        rig.projector.changes.emit(IdentityStateChange.AccountAdded(AccountId("someone")))
        runCurrent()

        assertEquals(1, rig.projector.published.size)
    }

    @Test
    fun publish_isNotCutShortByTheChangeItMakes() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.projector.broadcast)
        assertEquals(1, rig.projector.published.size)
    }

    @Test
    fun configChange_serverCleared_publishesTheEmptyList() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        runCurrent()

        rig.config.value = OrchestratorConfig()
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf<DeviceService>(turn), emptyList()), rig.projector.published)
    }

    @Test
    fun start_nothingConfiguredAndNothingCommitted_publishesNothing() = runTest {
        val rig = Rig(this, OrchestratorConfig(), buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        runCurrent()

        assertTrue(rig.projector.published.isEmpty())
    }

    @Test
    fun settingChange_withACommittedPushGateway_keepsTheGateway() = runTest {
        val rig = Rig(this, OrchestratorConfig(), buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.publisher.publishPushGateway(pushGateway)
        runCurrent()

        rig.config.value = turnConfig
        advanceTimeBy(5.seconds)
        rig.config.value = OrchestratorConfig()
        advanceTimeBy(5.seconds)

        assertEquals(
            listOf(listOf(pushGateway), listOf(turn, pushGateway), listOf(pushGateway)),
            rig.projector.published,
        )
    }

    @Test
    fun publishPushGateway_withAnOfferedServer_keepsTheServerAndWithdrawsOnlyTheGateway() = runTest {
        val rig = Rig(this, turnConfig, buildAttestedDeviceIdentity(crypto, "local"))
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        advanceTimeBy(5.seconds)

        rig.publisher.publishPushGateway(pushGateway)
        rig.publisher.publishPushGateway(pushGateway)
        rig.publisher.publishPushGateway(null)
        advanceTimeBy(5.seconds)

        assertEquals(listOf(listOf(turn), listOf(turn, pushGateway), listOf(turn)), rig.projector.published)
    }

    private suspend fun TestScope.rigOffering(key: String?): Rig {
        val rig = Rig(this, OrchestratorConfig(), buildAttestedDeviceIdentity(crypto, "local"))
        key?.let { rig.keyStore.putKey(KeySlot.PushGatewayFcmServiceAccount, it.encodeToByteArray()) }
        rig.store.insertLocalDevice(account, rig.device, provisional = false)
        rig.store.replaceDeviceServices(rig.device.deviceId, listOf(pushGateway))
        return rig
    }

    private suspend fun TestScope.foldChanges(rig: Rig) {
        rig.projector.changes.emit(IdentityStateChange.DeviceAdded(account, rig.device.deviceId))
        advanceTimeBy(5.seconds)
    }

    @Test
    fun committedPushGateway_keyInTheKeyring_stays() = runTest {
        val rig = rigOffering(serviceAccount())

        foldChanges(rig)

        assertTrue(rig.projector.published.isEmpty())
    }

    @Test
    fun committedPushGateway_keyMissingOrUnusable_isWithdrawn() = runTest {
        for (key in listOf(null, "not a key")) {
            val rig = rigOffering(key)

            foldChanges(rig)

            assertEquals(listOf(emptyList<DeviceService>()), rig.projector.published, "$key")
        }
    }

    @Test
    fun committedPushGateway_keyringNotAnswering_staysUntilItDoes() = runTest {
        val rig = rigOffering(null)
        rig.keyStore.unavailable = true

        foldChanges(rig)
        assertTrue(rig.projector.published.isEmpty())
        rig.keyStore.unavailable = false
        foldChanges(rig)

        assertEquals(1, rig.projector.published.size)
    }
}
