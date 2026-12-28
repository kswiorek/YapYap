package org.yapyap.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.SignedPreKey

/** One publish on the global chain, with what it carried. */
internal sealed interface GlobalPublish {
    data class GrantAdmin(val target: AccountId) : GlobalPublish
    data class RemoveAdmin(val target: AccountId) : GlobalPublish
    data class RemoveAccount(val target: AccountId, val successor: AccountId?) : GlobalPublish
    data class RemoveDevice(val target: PeerId) : GlobalPublish
    data class AccountMetadata(val entries: List<MetadataEntry>, val media: List<MediaEntry>) : GlobalPublish
    data class SignedKey(val key: SignedPreKey) : GlobalPublish
    data class NetworkPolicyUrl(val url: String) : GlobalPublish
    data class DeviceServices(val services: List<DeviceService>) : GlobalPublish
    data class Target(val target: PushTarget?) : GlobalPublish
}

/**
 * [NoopGlobalEventProjector] that records each publish in [published], in order. [onPublish] runs before the publish is
 * recorded (throwing there refuses it), [afterPublish] after: a test whose code reads the result back commits it there,
 * as the fold would. [emit] plays the fold's announcements. The publishes of onboarding are not recorded.
 */
internal class RecordingGlobalEventProjector : NoopGlobalEventProjector() {
    val published = mutableListOf<GlobalPublish>()
    var onPublish: suspend (GlobalPublish) -> Unit = {}
    var afterPublish: suspend (GlobalPublish) -> Unit = {}

    private val changes = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<IdentityStateChange> = changes.asSharedFlow()
    override val networkPolicySource = MutableStateFlow<NetworkPolicySource>(NetworkPolicySource.Default)

    suspend fun emit(change: IdentityStateChange) = changes.emit(change)

    inline fun <reified T : GlobalPublish> publishedOf(): List<T> = published.filterIsInstance<T>()

    private suspend fun publish(publish: GlobalPublish) {
        onPublish(publish)
        published += publish
        afterPublish(publish)
    }

    override suspend fun publishGrantAdmin(targetAccountId: AccountId) =
        publish(GlobalPublish.GrantAdmin(targetAccountId))

    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) =
        publish(GlobalPublish.RemoveAdmin(targetAccountId))

    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) =
        publish(GlobalPublish.RemoveAccount(targetAccountId, successorAccountId))

    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) =
        publish(GlobalPublish.RemoveDevice(targetDeviceId))

    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) =
        publish(GlobalPublish.AccountMetadata(entries, media))

    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = publish(GlobalPublish.SignedKey(spk))

    override suspend fun publishSetNetworkPolicySource(url: String) = publish(GlobalPublish.NetworkPolicyUrl(url))

    override suspend fun publishSetDeviceServices(services: List<DeviceService>) =
        publish(GlobalPublish.DeviceServices(services))

    override suspend fun publishSetPushTarget(target: PushTarget?) = publish(GlobalPublish.Target(target))
}
