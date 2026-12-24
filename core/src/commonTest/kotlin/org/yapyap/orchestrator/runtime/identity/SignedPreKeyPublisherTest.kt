package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.RecordingSignedPreKeyRotation
import org.yapyap.crypto.identity.buildAttestedDeviceIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.testfixtures.InMemoryIdentityStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

private class RecordingSetSignedPreKeyProjector : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    override val stateChanges: Flow<IdentityStateChange> = emptyFlow()
    val published = mutableListOf<SignedPreKey>()
    var failure: Exception? = null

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

    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) = Unit
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) {
        failure?.let { throw it }
        published += spk
    }
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = error("not used in this test")
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = error("not used in this test")

    override suspend fun publishSetPushTarget(target: PushTarget?) = error("not used")

    override suspend fun seedProvisionalMember(accountId: AccountId) = error("not used")
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = error("not used")
}

class SignedPreKeyPublisherTest {

    private val crypto = DefaultCryptoProvider()
    private val account = AccountId("local-account")

    private inner class Rig(
        val store: InMemoryIdentityStore,
        val rotation: RecordingSignedPreKeyRotation,
        val projector: RecordingSetSignedPreKeyProjector,
        val publisher: SignedPreKeyPublisher,
    ) {
        suspend fun insertLocalDevice(provisional: Boolean): DeviceIdentity {
            val device = buildAttestedDeviceIdentity(crypto, "local")
            store.insertLocalDevice(account, device, provisional)
            return device
        }
    }

    private suspend fun rig(due: Boolean = true): Rig {
        val store = InMemoryIdentityStore()
        val rotation = RecordingSignedPreKeyRotation()
        if (due) rotation.due = buildAttestedDeviceIdentity(crypto, "due").signedPreKey
        val projector = RecordingSetSignedPreKeyProjector()
        return Rig(store, rotation, projector, SignedPreKeyPublisher(rotation, projector, store))
    }

    @Test
    fun run_localDeviceMissing_publishesNothing() = runTest {
        val rig = rig()

        rig.publisher.run()

        assertTrue(rig.projector.published.isEmpty())
        assertTrue(rig.rotation.published.isEmpty())
    }

    @Test
    fun run_localDeviceProvisional_publishesNothing() = runTest {
        val rig = rig()
        rig.insertLocalDevice(provisional = true)

        rig.publisher.run()

        assertTrue(rig.projector.published.isEmpty())
        assertTrue(rig.rotation.published.isEmpty())
    }

    @Test
    fun run_localDeviceBanned_publishesNothing() = runTest {
        val rig = rig()
        val device = rig.insertLocalDevice(provisional = false)
        rig.store.tombstoneDevice(device.deviceId)

        rig.publisher.run()

        assertTrue(rig.projector.published.isEmpty())
        assertTrue(rig.rotation.published.isEmpty())
    }

    @Test
    fun run_nothingDue_publishesNothing() = runTest {
        val rig = rig(due = false)
        rig.insertLocalDevice(provisional = false)

        rig.publisher.run()

        assertTrue(rig.projector.published.isEmpty())
        assertTrue(rig.rotation.published.isEmpty())
    }

    @Test
    fun run_dueKeyOnConfirmedActiveDevice_publishesItAndMarksItPublished() = runTest {
        val rig = rig()
        rig.insertLocalDevice(provisional = false)
        val due = checkNotNull(rig.rotation.due)

        rig.publisher.run()

        assertEquals(listOf(due), rig.projector.published)
        assertEquals(listOf(due.id), rig.rotation.published)
    }

    @Test
    fun run_publishFails_doesNotMarkPublished() = runTest {
        val rig = rig()
        rig.insertLocalDevice(provisional = false)
        rig.projector.failure = IllegalStateException("frontier unavailable")

        assertFailsWith<IllegalStateException> { rig.publisher.run() }

        assertTrue(rig.rotation.published.isEmpty())
    }
}
