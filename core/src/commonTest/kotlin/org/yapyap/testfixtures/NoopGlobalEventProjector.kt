package org.yapyap.testfixtures

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.GenesisHash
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
import kotlin.time.Instant

/** [GlobalEventProjector] that commits nothing; tests override what they observe or drive. */
internal open class NoopGlobalEventProjector : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    override val stateChanges: Flow<IdentityStateChange> = emptyFlow()
    override fun start(scope: CoroutineScope) = Unit
    override suspend fun stop() = Unit
    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) = Unit

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) = Unit
    override suspend fun publishOwnAccountDevice(invite: Invite) = Unit
    override suspend fun publishRelayedDevice(request: RecoveryRequest) = Unit
    override suspend fun publishGrantAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) = Unit
    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) = Unit
    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) = Unit
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = Unit
    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)
    override suspend fun publishSetNetworkPolicySource(url: String) = Unit
    override suspend fun publishSetDeviceServices(services: List<DeviceService>) = Unit
    override suspend fun publishSetPushTarget(target: PushTarget?) = Unit
    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) = Unit
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = emptyList()
    override suspend fun seedProvisionalMember(accountId: AccountId) = Unit
    override suspend fun genesisHash(): GenesisHash? = null
    override suspend fun pinGenesis(genesis: GenesisHash) = Unit
}
