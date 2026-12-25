package org.yapyap.orchestrator.push

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.fold.global.GlobalEventProjector
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.fold.global.NetworkPolicySource
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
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
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.testfixtures.FakeIdentityResolver
import org.yapyap.testfixtures.FakePush
import org.yapyap.testfixtures.InMemoryIdentityStore
import kotlin.time.Instant

internal val LOCAL_ACCOUNT = AccountId("local-account")
internal val LOCAL_DEVICE = PeerId("local-device")
internal val GATEWAY_ACCOUNT = AccountId("gateway-account")
internal val GATEWAY_DEVICE = PeerId("gateway-device")
internal val OTHER_GATEWAY_DEVICE = PeerId("other-gateway-device")
internal val PLAIN_DEVICE = PeerId("plain-device")

internal const val PROJECT_ID = "network-push"
internal val FCM_CONFIG = FcmClientConfig(PROJECT_ID, "1:42:android:abc", "AIza-public", "42")

/** A service-account key file the fake key formats accept, for [PROJECT_ID] unless another is given. */
internal fun serviceAccount(project: String = PROJECT_ID, key: String = "key-1"): String =
    """{"type":"service_account","project_id":"$project","private_key":"$key"}"""

/** Judges keys without the real parsers or Google: a service account is the JSON [serviceAccount] writes. */
internal class FakePushGatewayKeys : PushGatewayKeys {
    /** What Google answers about a key for a project. */
    var access: (project: String) -> FcmAccess = { FcmAccess.GRANTED }

    /** The projects Google was asked about, in order. */
    val asked = mutableListOf<String>()

    override suspend fun checkFcmAccess(serviceAccountJson: String, projectId: String): FcmAccess {
        if (!serviceAccountJson.startsWith("""{"type":"service_account"""")) return FcmAccess.UNUSABLE_KEY
        asked += projectId
        return access(projectId)
    }
}

/**
 * The global projector as far as the push setup uses it: a publish commits straight into [store] for [local], as the
 * fold would, and emits its change. With [refusal] set, a publish throws it and appends nothing.
 */
internal class FakeGlobalEventProjector(
    private val store: InMemoryIdentityStore,
    private val local: PeerId = LOCAL_DEVICE,
) : GlobalEventProjector {
    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? = null
    private val changes = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<IdentityStateChange> = changes.asSharedFlow()

    var refusal: DagException? = null

    val publishedServices = mutableListOf<List<DeviceService>>()
    val publishedTargets = mutableListOf<PushTarget?>()

    suspend fun emit(change: IdentityStateChange) = changes.emit(change)

    override suspend fun publishSetDeviceServices(services: List<DeviceService>) {
        refusal?.let { throw it }
        publishedServices += services
        store.replaceDeviceServices(local, services)
        changes.emit(IdentityStateChange.DeviceServicesChanged(local))
    }

    override val networkPolicySource: StateFlow<NetworkPolicySource> =
        MutableStateFlow(NetworkPolicySource.Default)

    override suspend fun publishSetNetworkPolicySource(url: String) = error("not used")

    override suspend fun publishSetPushTarget(target: PushTarget?) {
        refusal?.let { throw it }
        publishedTargets += target
        store.setDevicePushTarget(local, target)
        changes.emit(IdentityStateChange.PushTargetChanged(local))
    }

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
    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) = error("not used")
    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) =
        error("not used")

    override suspend fun seedProvisionalMember(accountId: AccountId) = error("not used")
    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> = error("not used")
}

/**
 * This device and another account, "Gina", with [GATEWAY_DEVICE], [OTHER_GATEWAY_DEVICE] and [PLAIN_DEVICE], over
 * in-memory stores, once [seed]ed. Nothing offers a gateway until a test says so.
 */
internal class PushSetupWorld {
    val store = InMemoryIdentityStore()
    val projector = FakeGlobalEventProjector(store)
    val push = FakePush()
    val localIdentity = FakeIdentityResolver(localAccountId = LOCAL_ACCOUNT, localDeviceId = LOCAL_DEVICE)

    private var keyCounter = 0

    /** Adds the accounts and devices; this device stays provisional unless [confirmed]. */
    suspend fun seed(confirmed: Boolean = true) {
        store.insertLocalAccount(AccountIdentity(LOCAL_ACCOUNT, "Lou"), AccountRole.MEMBER, provisional = !confirmed)
        store.insertLocalDevice(LOCAL_ACCOUNT, deviceIdentity(LOCAL_DEVICE), provisional = !confirmed)
        store.insertPeerAccount(
            AccountIdentity(GATEWAY_ACCOUNT, "Gina"),
            AccountRole.MEMBER,
            IdentityStatus.ACTIVE,
            "Gina",
            provisional = false,
        )
        for (device in listOf(GATEWAY_DEVICE, OTHER_GATEWAY_DEVICE, PLAIN_DEVICE)) {
            store.insertPeerDevice(GATEWAY_ACCOUNT, DeviceType.HEADLESS, deviceIdentity(device), ENDPOINT, provisional = false)
        }
    }

    private fun deviceIdentity(device: PeerId): DeviceIdentity {
        keyCounter++
        return DeviceIdentity(
            deviceId = device,
            signingKey = SigningPublicKey(byteArrayOf(keyCounter.toByte())),
            encryptionKey = EncryptionPublicKey(byteArrayOf(keyCounter.toByte())),
        )
    }

    companion object {
        val ENDPOINT = TorEndpoint(onionAddress = "gateway.onion", port = 80)

        /** What the projector throws while the global frontier can't be chained onto. */
        fun frontierUnavailable(): DagException = DagException.FrontierUnavailable(RoomId.GLOBAL)
    }
}

/** Endpoints that answer each trial with [answer] and record the targets tried. */
internal class FakeAlertEndpoints(var answer: AlertEndpointAnswer = AlertEndpointAnswer.ACCEPTED) : AlertEndpoints {
    val tried = mutableListOf<PushTarget.UnifiedPush>()
    private var made: Byte = 0

    /** Each target gets keys of its own, as the real ones do. */
    override suspend fun targetFor(endpointUrl: String): PushTarget.UnifiedPush {
        val seed = made++
        return PushTarget.UnifiedPush(endpointUrl, ByteArray(65) { if (it == 0) 4 else seed }, ByteArray(16) { seed })
    }

    override suspend fun tryOut(target: PushTarget.UnifiedPush): AlertEndpointAnswer {
        tried += target
        return answer
    }
}
