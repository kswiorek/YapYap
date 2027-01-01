package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagEngine
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.MessageDraft
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.fold.graph.ancestorClosures
import org.yapyap.orchestrator.fold.graph.canonicalOrder
import org.yapyap.orchestrator.fold.graph.childAdjacency
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.identity.IdentityWriter
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.metadata.admittedFields
import org.yapyap.orchestrator.pipeline.InboundMessagePipeline
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.orchestrator.store.NetworkGenesisStore
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.orchestrator.sync.audienceOf
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.GenesisHash
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataBounds
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.RecoveryRequest
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.router.MessageCarrier
import kotlin.time.Instant

/**
 * Committed fold diff of the global control room. Consumers: the onboarding provider
 * (own-device anchoring → COMPLETE), the pending-reverify hook, the sprint-4d firewall, UI.
 */
internal sealed interface IdentityStateChange {
    data class AccountAdded(val accountId: AccountId) : IdentityStateChange
    data class AccountRemoved(val accountId: AccountId) : IdentityStateChange
    data class AdminGranted(val accountId: AccountId) : IdentityStateChange
    data class AdminRevoked(val accountId: AccountId) : IdentityStateChange

    /** The owner handover landed: [from] removed itself, [to] is admin + owner atomically. */
    data class OwnerTransferred(val from: AccountId, val to: AccountId) : IdentityStateChange
    data class DeviceAdded(val accountId: AccountId, val deviceId: PeerId) : IdentityStateChange
    data class DeviceRemoved(val deviceId: PeerId) : IdentityStateChange

    /** The account's committed metadata node changed (its profile text or media may differ now). */
    data class AccountMetadataChanged(val accountId: AccountId) : IdentityStateChange

    /** The device's committed services changed: a new `SetDeviceServices`, or the device's removal cleared them. */
    data class DeviceServicesChanged(val deviceId: PeerId) : IdentityStateChange

    /** The device's push target changed: a new one, or none once it cleared it or was banned. */
    data class PushTargetChanged(val deviceId: PeerId) : IdentityStateChange
}

/** The network's policy file as the chain names it (docs/modules/updates.md §2.2). */
internal sealed interface NetworkPolicySource {
    /** The global room has not been folded since this start: what the chain names is not known yet. */
    data object Unfolded : NetworkPolicySource

    /** No admin named a file, or the last one returned to the upstream default. */
    data object Default : NetworkPolicySource

    data class Url(val url: String) : NetworkPolicySource
}

/**
 * Sole writer of chain-derived identity columns (`accounts` / `devices`).
 *
 * Two roles in one class:
 *  - **control-plane writer**: the `publish*` functions are the only way identity events enter
 *    the DAG. Each call appends to the global room (signed by the local device via
 *    [DagEngine.append]), folds + commits synchronously, then broadcasts to the room members.
 *    The sponsor service and the recovery responder are thin callers over these.
 *    The `DagException.FrontierUnavailable` refusal propagates: when the global room holds
 *    messages but its chainable frontier is empty (every tip parked on an open gap, or no
 *    tip VERIFIED yet), nothing is appended and nothing is broadcast — callers map it to a
 *    domain failure (the future AccountService, the sponsor flow's `SponsorRefusal`).
 *    Every `publish*` but the genesis also refuses with `DagException.LocalDeviceUnconfirmed`
 *    until the fold has committed this device's own Add event.
 *  - **projector**: re-folds the global room on every ingest trigger and on boot, verifies each
 *    event against shadow-state keys, flips PENDING → VERIFIED/REJECTED, and commits the merge.
 *
 * The projector never touches private keys — consent signatures ([Invite.accountKeySignature],
 * [RecoveryRequest.accountSignature], genesis) are computed by the callers that hold the
 * account key; the fold only verifies them against fold-state pub keys via [CryptoProvider]
 * primitives (never the live-table-backed `SignatureProvider`).
 *
 * The fold itself lives in `GlobalFold`: this class owns scaffolding (canonical order,
 * genesis, reachability), the storage-backed verdict write and the merge commit; the pure
 * replay/restart core ([replayFold]/[foldToFixpoint]) is shared with the dynamics fuzzer.
 */
internal interface GlobalEventProjector {
    val stateChanges: Flow<IdentityStateChange>

    /** The network's policy file from the last committed fold; [NetworkPolicySource.Unfolded] before the first. */
    val networkPolicySource: StateFlow<NetworkPolicySource>

    /**
     * When [deviceId] joined the network, by its `AddDevice` node; null while the fold doesn't know the device. Waits
     * for the boot fold.
     */
    suspend fun deviceAddedAt(deviceId: PeerId): Instant?

    fun start(scope: CoroutineScope)
    suspend fun stop()

    /**
     * Genesis (create-new-network): AddAccount (DAG root, `prevId == null`, owner by definition)
     * + AddDevice self-introduction (branch 3, authorized by [accountKeySignature]).
     * The global room must be empty — the DAG structure itself enforces the "only once".
     */
    suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    )

    /**
     * New-account sponsorship (§8.1): AddAccount + AddDevice back-to-back with the same signer
     * (branch 2, authorized by the invite's `accountKeySignature`), plus GrantAdmin when
     * [grantAdmin] — fail-fast on the local admin role BEFORE appending anything.
     */
    suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean)

    /** Add-device to the sponsor's own account (branch 1 — the invite carries no account). */
    suspend fun publishOwnAccountDevice(invite: Invite)

    /** Recovery relay (§8.2 phase 2): AddDevice carrying the request's `accountSignature` as the
     *  `key_signature` (branch 3). */
    suspend fun publishRelayedDevice(request: RecoveryRequest)

    suspend fun publishGrantAdmin(targetAccountId: AccountId)
    suspend fun publishRemoveAdmin(targetAccountId: AccountId)

    /**
     * Remove-account publish. [successorAccountId] is the owner handover (§3): honored only
     * as the owner's own removal carrying a valid successor — any other removal carrying
     * one is ignored whole by the fold, so fail-fast refusals live in the service layer.
     */
    suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId? = null)
    suspend fun publishRemoveDevice(targetDeviceId: PeerId)

    /** Rotates this device's signed prekey: appends `SetSignedPreKey`; the fold activates it. */
    suspend fun publishSetSignedPreKey(spk: SignedPreKey)


    /**
     * Names the network's policy file: appends `SetNetworkPolicySource` carrying [url] (empty: the upstream default),
     * folds and commits. The fold ignores it unless the local account is an admin; the service layer refuses first.
     */
    suspend fun publishSetNetworkPolicySource(url: String)

    /**
     * Whole-replaces the local account's metadata: appends `UpdateAccountMetadata` carrying [entries]
     * and [media] (null refs are ill-formed here), folds and commits, then pushes the hot media to the
     * other active global members. The pull leg covers a push that fails.
     */
    suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>)

    /**
     * Whole-replaces the services this device offers: appends `SetDeviceServices`; the fold commits it. An empty
     * list withdraws them all. A [DeviceService.Unknown] is refused: a device publishes only kinds it knows.
     */
    suspend fun publishSetDeviceServices(services: List<DeviceService>)

    /**
     * Publishes this device's push target, or clears it with null: appends `SetPushTarget`; the fold commits it. A
     * [PushTarget.Unknown] is refused.
     */
    suspend fun publishSetPushTarget(target: PushTarget?)

    /**
     * Provisional GLOBAL membership for an account the chain has not committed yet: the
     * local account right after setup, or the sponsor named in an intro. Insert-or-update,
     * and overwritten by the next fold that knows the account; nothing else outside the
     * fold writes GLOBAL membership.
     */
    suspend fun seedProvisionalMember(accountId: AccountId)

    /** The genesis this device holds to, for the newcomers it lets in; null until it is known. Waits for the boot fold. */
    suspend fun genesisHash(): GenesisHash?

    /**
     * Holds this device to the [genesis] its sponsor's intro named. Ignored once the device is confirmed: from then on
     * nothing changes which network it belongs to.
     */
    suspend fun pinGenesis(genesis: GenesisHash)

    /**
     * Still-active devices whose branch-1 `AddDevice` was authored by [authorDeviceId], per the
     * last committed fold — the cascade-ban source set for the ban UI (ban-first-then-query:
     * the set is frozen once the ban lands, docs/modules/global events.md §3). Empty until the first
     * fold completes.
     */
    suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId>
}

internal class DefaultGlobalEventProjector(
    private val dagEngine: DagEngine,
    private val pipeline: InboundMessagePipeline,
    private val messageRepository: MessageRepository,
    private val identityReader: IdentityReader,
    private val identityWriter: IdentityWriter,
    private val localIdentity: LocalIdentity,
    private val roomRepository: RoomRepository,
    private val messageCarrier: MessageCarrier,
    private val cryptoProvider: CryptoProvider,
    private val metadata: MetadataRepository,
    private val config: StateFlow<OrchestratorConfig>,
    private val mediaPush: MediaPush,
    private val genesisStore: NetworkGenesisStore,
) : GlobalEventProjector {

    private val _stateChanges = MutableSharedFlow<IdentityStateChange>(extraBufferCapacity = 64)
    override val stateChanges: Flow<IdentityStateChange> = _stateChanges.asSharedFlow()

    private val _networkPolicySource = MutableStateFlow<NetworkPolicySource>(NetworkPolicySource.Unfolded)
    override val networkPolicySource: StateFlow<NetworkPolicySource> = _networkPolicySource.asStateFlow()

    /** Serializes all fold triggers (publish path, ingest collector, boot). */
    private val foldMutex = Mutex()

    /** Last committed projection (null until the first fold — the first fold sets the baseline silently). */
    private var lastCommit: FoldOutput? = null

    /**
     * The metadata budget of the last commit (null until the first one). The budget decides which entries are
     * committed, so a change rewrites every account's metadata rows and refreshes its subscribers.
     */
    private var lastCommitBudget: Int? = null

    /** Devices of the last committed fold, backing [activeDevicesAddedBy]. */
    private var lastFoldDevices: Map<PeerId, FoldDevice> = emptyMap()

    /** Completes when the boot fold ended, or failed. */
    private val bootFolded = CompletableDeferred<Unit>()

    override suspend fun deviceAddedAt(deviceId: PeerId): Instant? {
        bootFolded.await()
        val device = foldMutex.withLock { lastFoldDevices[deviceId] } ?: return null
        return messageRepository.findById(device.nodeId)?.payload?.createdAt
    }

    private var collectJob: Job? = null
    private var reverifyJob: Job? = null
    private var scope: CoroutineScope? = null

    override fun start(scope: CoroutineScope) {
        this.scope = scope
        // Boot fold: commits whatever global history is already stored (idempotent full re-fold).
        // The GLOBAL room itself is seeded by the schema (docs/modules/global events.md §9).
        scope.launch {
            try {
                foldAndCommit("boot")
            } finally {
                bootFolded.complete(Unit)
            }
        }
        if (collectJob?.isActive == true) return
        // Chat messages wait PENDING on authors we can't resolve yet: a newly committed device
        // may resolve them (docs/modules/room events.md §10), and the boot sweep re-checks them all.
        reverifyJob = scope.launch {
            stateChanges.collect { change ->
                if (change is IdentityStateChange.DeviceAdded) dagEngine.reverifyPendingFor(change.deviceId)
            }
        }
        scope.launch { dagEngine.reverifyAllPending() }
        // Local appends bypass the pipeline, so every trigger here is a remote insert.
        // At 20–40 users the global log is tiny: a full re-fold on every trigger is
        // correct and cheap (optimize with watermarks only if ever needed).
        collectJob = scope.launch {
            pipeline.ingestResults.collect { result ->
                if (result.payload.roomId == RoomId.GLOBAL) foldAndCommit("ingest")
            }
        }
    }

    override suspend fun stop() {
        collectJob?.cancel()
        collectJob = null
        reverifyJob?.cancel()
        reverifyJob = null
        scope = null
    }

    override suspend fun seedProvisionalMember(accountId: AccountId) {
        roomRepository.upsertMember(RoomId.GLOBAL, accountId, RoomMemberRole.MEMBER)
    }

    override suspend fun genesisHash(): GenesisHash? {
        bootFolded.await()
        return genesisStore.pinned()
    }

    override suspend fun pinGenesis(genesis: GenesisHash) = foldMutex.withLock {
        if (identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) genesisStore.pin(genesis)
    }

    override suspend fun publishGenesisAccount(
        account: AccountIdentity,
        device: DeviceIdentity,
        deviceType: DeviceType,
        torEndpoint: TorEndpoint,
        accountKeySignature: ByteArray,
    ) {
        require(!messageRepository.hasMessages(RoomId.GLOBAL)) {
            "genesis requires an empty global room"
        }
        val accountKey = requireNotNull(account.signingKey) { "genesis requires the account public key" }
        require(accountKeySignature.isNotEmpty()) { "genesis requires the account signature over the device binding" }
        val spk = devicePreKey(device)
        // The one write before confirmation: these two events are what confirm the genesis device.
        val genesis = append(
            GlobalEventPayload.AddAccount(
                accountId = account.accountId,
                accountSigningPublicKey = accountKey.bytes,
                displayName = account.displayName,
            ),
        )
        // Replaces the pin an abandoned onboarding into another network may have left.
        genesisStore.pin(hashOf(genesis))
        val deviceAdd = append(
            GlobalEventPayload.AddDevice(
                accountId = account.accountId,
                deviceId = device.deviceId,
                signingPublicKey = device.signingKey.bytes,
                encryptionPublicKey = device.encryptionKey.bytes,
                torEndpoint = torEndpoint,
                deviceType = deviceType,
                keySignature = accountKeySignature,
                signedPreKeyId = spk?.first,
                signedPreKeyPublicKey = spk?.second,
                signedPreKeySignature = spk?.third,
            ),
        )
        commitAppended(listOf(genesis, deviceAdd))
    }

    override suspend fun publishSponsoredNewAccount(invite: Invite, grantAdmin: Boolean) {
        val account = requireNotNull(invite.account) {
            "sponsored new-account publish requires invite.account"
        }
        val accountKey = requireNotNull(account.signingKey) {
            "sponsored new-account publish requires the account public key"
        }
        val keySignature = requireNotNull(invite.accountKeySignature) {
            "sponsored new-account publish requires invite.accountKeySignature"
        }
        // Fail fast: GrantAdmin is valid only if the sponsor is admin at this fold position.
        check(!grantAdmin || identityReader.isLocalAccountAdmin()) {
            "local account is not an admin"
        }
        val spk = devicePreKey(invite.device)
        val events = mutableListOf(
            GlobalEventPayload.AddAccount(
                accountId = account.accountId,
                accountSigningPublicKey = accountKey.bytes,
                displayName = account.displayName,
            ),
            GlobalEventPayload.AddDevice(
                accountId = account.accountId,
                deviceId = invite.device.deviceId,
                signingPublicKey = invite.device.signingKey.bytes,
                encryptionPublicKey = invite.device.encryptionKey.bytes,
                torEndpoint = invite.torEndpoint,
                deviceType = invite.deviceType,
                keySignature = keySignature,
                signedPreKeyId = spk?.first,
                signedPreKeyPublicKey = spk?.second,
                signedPreKeySignature = spk?.third,
            ),
        )
        // GrantAdmin is a separate event, never a field of AddAccount (admin status is
        // derived from the log).
        if (grantAdmin) events += GlobalEventPayload.GrantAdmin(account.accountId)
        publish(events)
    }

    override suspend fun publishOwnAccountDevice(invite: Invite) {
        require(invite.account == null) { "own-account device publish takes an account-less invite" }
        val localAccount = localIdentity.getLocalAccountIdentity()
        val spk = devicePreKey(invite.device)
        publish(
            listOf(
                GlobalEventPayload.AddDevice(
                    accountId = localAccount.accountId,
                    deviceId = invite.device.deviceId,
                    signingPublicKey = invite.device.signingKey.bytes,
                    encryptionPublicKey = invite.device.encryptionKey.bytes,
                    torEndpoint = invite.torEndpoint,
                    deviceType = invite.deviceType,
                    // Branch 1: the sponsor's own authorship is the authorization — a sibling
                    // device does not hold the account private key, so no keySignature exists.
                    keySignature = null,
                    signedPreKeyId = spk?.first,
                    signedPreKeyPublicKey = spk?.second,
                    signedPreKeySignature = spk?.third,
                ),
            ),
        )
    }

    override suspend fun publishRelayedDevice(request: RecoveryRequest) {
        requireNotNull(request.account.signingKey) { "relayed device publish requires the account public key" }
        require(request.accountSignature.isNotEmpty()) { "relayed device publish requires request.accountSignature" }
        val spk = devicePreKey(request.device)
        publish(
            listOf(
                GlobalEventPayload.AddDevice(
                    accountId = request.account.accountId,
                    deviceId = request.device.deviceId,
                    signingPublicKey = request.device.signingKey.bytes,
                    encryptionPublicKey = request.device.encryptionKey.bytes,
                    torEndpoint = request.torEndpoint,
                    deviceType = request.deviceType,
                    keySignature = request.accountSignature,
                    signedPreKeyId = spk?.first,
                    signedPreKeyPublicKey = spk?.second,
                    signedPreKeySignature = spk?.third,
                ),
            ),
        )
    }

    override suspend fun publishGrantAdmin(targetAccountId: AccountId) {
        publish(listOf(GlobalEventPayload.GrantAdmin(targetAccountId)))
    }

    override suspend fun publishSetNetworkPolicySource(url: String) {
        publish(listOf(GlobalEventPayload.SetNetworkPolicySource(url)))
    }

    override suspend fun publishRemoveAdmin(targetAccountId: AccountId) {
        publish(listOf(GlobalEventPayload.RemoveAdmin(targetAccountId)))
    }

    override suspend fun publishRemoveAccount(targetAccountId: AccountId, successorAccountId: AccountId?) {
        publish(listOf(GlobalEventPayload.RemoveAccount(targetAccountId, successorAccountId)))
    }

    override suspend fun publishRemoveDevice(targetDeviceId: PeerId) {
        publish(listOf(GlobalEventPayload.RemoveDevice(targetDeviceId)))
    }

    override suspend fun publishSetSignedPreKey(spk: SignedPreKey) {
        publish(listOf(GlobalEventPayload.SetSignedPreKey(spk.publicKey.bytes, spk.signature)))
    }

    override suspend fun publishUpdateAccountMetadata(entries: List<MetadataEntry>, media: List<MediaEntry>) {
        publish(listOf(GlobalEventPayload.UpdateAccountMetadata(entries, media)))
        mediaPush.pushHot(RoomId.GLOBAL, media)
    }

    override suspend fun publishSetDeviceServices(services: List<DeviceService>) {
        require(services.none { it is DeviceService.Unknown }) { "a device publishes only service kinds it knows" }
        publish(listOf(GlobalEventPayload.SetDeviceServices(services)))
    }

    override suspend fun publishSetPushTarget(target: PushTarget?) {
        require(target !is PushTarget.Unknown) { "a device publishes only push target kinds it knows" }
        publish(listOf(GlobalEventPayload.SetPushTarget(target)))
    }

    override suspend fun activeDevicesAddedBy(authorDeviceId: PeerId): List<PeerId> =
        lastFoldDevices.values
            .filter { it.branch1 && it.addedBy == authorDeviceId && it.status == IdentityStatus.ACTIVE }
            .map { it.deviceId }
            .sortedBy { it.id }

    /**
     * The device's current signed prekey as AddDevice material (id + public key + signature),
     * or null when the record carries none. The fold verifies the signature against the
     * device signing key from the same event and commits it as the device's SPK, so any
     * member can initiate E2EE straight from the fold.
     */
    private fun devicePreKey(device: DeviceIdentity): Triple<String, ByteArray, ByteArray>? =
        device.signedPreKey?.let { Triple(it.id.value, it.publicKey.bytes, it.signature) }

    /**
     * Shared writer path, refused until this device is confirmed: append (DagEngine signs with
     * the local device key and chains off the room tail) → fold + commit synchronously (the
     * intro's dagHead must already include the new nodes) → broadcast via the standard message
     * path (sync stays the fallback).
     */
    private suspend fun publish(events: List<GlobalEventPayload>) {
        // Unconfirmed, this device would write as an account the chain may not hold (a stand-in), or before it
        // holds what its sponsor knew; every other room is gated by the engine.
        if (identityReader.isDeviceProvisional(localIdentity.getLocalDeviceId())) {
            throw DagException.LocalDeviceUnconfirmed()
        }
        commitAppended(events.map { append(it) })
    }

    private suspend fun append(event: GlobalEventPayload): DagPayload =
        dagEngine.append(RoomId.GLOBAL, MessageDraft.GlobalEvent(event))

    private suspend fun commitAppended(nodes: List<DagPayload>) {
        foldAndCommit("publish")
        broadcast(nodes)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.MESSAGE_APPENDED,
            message = "Global events published to the control DAG",
            fields = mapOf(
                "eventKinds" to nodes.filterIsInstance<DagPayload.GlobalEvent>()
                    .map { it.decodeEvent()::class.simpleName },
                "nodeCount" to nodes.size,
            ),
        )
    }

    private suspend fun broadcast(nodes: List<DagPayload>) {
        val members = roomRepository.membersOfRoom(RoomId.GLOBAL)
        coroutineScope {
            nodes.flatMap { node ->
                members.map { member -> async { messageCarrier.sendMessage(member, node, audienceOf(node)) } }
            }.awaitAll()
        }
        AppLog.debug(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.OUTBOX_MESSAGE_QUEUED,
            message = "Global events broadcast to room members",
            fields = mapOf("nodeCount" to nodes.size, "memberCount" to members.size),
        )
    }

    /** Fold + commit; the fold owns verdicts and flags in GLOBAL. */
    private suspend fun foldAndCommit(trigger: String) {
        foldMutex.withLock {
            val rows = messageRepository.findAllInRoom(RoomId.GLOBAL)
            if (rows.isEmpty()) {
                if (lastCommit == null) lastCommit = FoldOutput(emptyMap(), emptyMap(), null)
                return
            }
            val byId = rows.associateBy { it.payload.messageId }
            val children = childAdjacency(byId)
            val order = canonicalOrder(byId, children)
            val ancestors = ancestorClosures(byId)
            val pinned = genesisStore.pinned()
            val genesis = if (pinned != null) pinnedGenesis(byId, pinned) else electGenesis(byId, children)
            val reachable = reachableFrom(byId, children, genesis)
            val genesisKey = genesisSelfIntroKey(order, byId, genesis)
            val nodes = HashMap<MessageId, FoldNode>(byId.size)
            for ((id, row) in byId) nodes[id] = foldNodeOf(row)
            val crypto = object : FoldCrypto {
                override suspend fun verifyAuthor(key: ByteArray, msg: ByteArray, sig: ByteArray): Boolean =
                    cryptoProvider.verifyDetached(SigningPublicKey(key), msg, sig)

                override suspend fun verifyBinding(key: ByteArray, binding: ByteArray, sig: ByteArray): Boolean =
                    cryptoProvider.verifyDetached(SigningPublicKey(key), binding, sig)
            }

            val current = foldToFixpoint(
                order, nodes, ancestors, reachable, genesis, genesisKey, crypto,
                onOscillation = {
                    AppLog.warn(
                        component = LogComponent.ORCHESTRATOR,
                        event = LogEvent.GLOBAL_FOLD_BAN_DIVERGED,
                        message = "Fold restart loop oscillated; kept the maximal-revocation fixpoint",
                        fields = mapOf("trigger" to trigger),
                    )
                },
            )
            for ((messageId, verdict) in current.verdicts) {
                if (byId.getValue(messageId).verificationState != verdict) {
                    messageRepository.updateVerificationState(messageId, verdict)
                }
            }
            // Promote flags false->true where reachable with all ancestors VERIFIED.
            for (id in order) {
                if (id !in reachable) continue
                if (byId.getValue(id).ancestryComplete) continue
                if (ancestors.getValue(id)
                        .all { current.verdicts[it] == org.yapyap.orchestrator.dag.VerificationState.VERIFIED }
                ) {
                    messageRepository.updateAncestryComplete(id, complete = true)
                }
            }
            // Before the commit, whose DeviceAdded ends the onboarding: a confirmed device holds to its network for good.
            if (pinned == null && genesis != null && localIdentity.getLocalDeviceId() in current.output.devices) {
                genesisStore.pin(hashOf(byId.getValue(genesis.nodeId).payload))
            }
            commit(current, nodes, trigger)
            lastFoldDevices = current.output.devices
        }
    }

    /**
     * Storage→core adapter: decodes one row. A node this version cannot read is unsupported
     * (the core assigns UNSUPPORTED); otherwise a null event = proven forgery (the core assigns
     * REJECTED). Id-derivation is precomputed here.
     */
    private suspend fun foldNodeOf(row: StoredMessage): FoldNode {
        val payload = row.payload
        val event = runCatching {
            (payload as? DagPayload.GlobalEvent)?.decodeEvent()
        }.getOrNull()
        // Id-derivation assertion (self-certifying ids), precomputed here so the core
        // stays crypto-free apart from the [FoldCrypto] oracles.
        val derivationOk = when (event) {
            is GlobalEventPayload.AddAccount ->
                cryptoProvider.accountIdFromPublicKey(SigningPublicKey(event.accountSigningPublicKey)) == event.accountId

            is GlobalEventPayload.AddDevice ->
                cryptoProvider.peerIdFromPublicKey(SigningPublicKey(event.signingPublicKey)) == event.deviceId

            is GlobalEventPayload.GrantAdmin,
            is GlobalEventPayload.RemoveAdmin,
            is GlobalEventPayload.RemoveAccount,
            is GlobalEventPayload.RemoveDevice,
            is GlobalEventPayload.SetSignedPreKey,
            is GlobalEventPayload.SetDeviceServices,
            is GlobalEventPayload.SetNetworkPolicySource,
            is GlobalEventPayload.UpdateAccountMetadata,
            is GlobalEventPayload.SetPushTarget,
            is GlobalEventPayload.Unknown,
            null -> true
        }
        return FoldNode(
            id = payload.messageId,
            authorDeviceId = payload.authorDeviceId,
            senderAccountId = payload.senderAccountId,
            prevIds = payload.prevIds,
            authorSignature = payload.authorSignature,
            signingBytes = payload.signedBytes(),
            event = event,
            unsupported = (payload is DagPayload.Opaque && payload.foldRelevant) || event is GlobalEventPayload.Unknown,
            derivationOk = derivationOk,
        )
    }

    /** Stored-graph helpers live in `fold/graph` (shared with the room tier). */

    private suspend fun hashOf(genesis: DagPayload): GenesisHash =
        GenesisHash(cryptoProvider.sha256(genesis.signedBytes()))

    /** The parentless `AddAccount` events: the genesis, and any root somebody forged. */
    private fun genesisCandidates(byId: Map<MessageId, StoredMessage>): List<GenesisInfo> =
        byId.values.mapNotNull { row ->
            val event = runCatching { (row.payload as? DagPayload.GlobalEvent)?.decodeEvent() }.getOrNull()
            if (row.payload.prevIds.isEmpty() && event is GlobalEventPayload.AddAccount) {
                GenesisInfo(row.payload.messageId, event.accountId)
            } else null
        }

    /** The genesis this device holds to (§3), or null while it has not arrived. */
    private suspend fun pinnedGenesis(byId: Map<MessageId, StoredMessage>, pinned: GenesisHash): GenesisInfo? =
        genesisCandidates(byId).firstOrNull { hashOf(byId.getValue(it.nodeId).payload) == pinned }

    /**
     * The genesis of a device that holds to none yet (§3): the candidate with the most transitive descendants. Only a
     * device confirmed before pins existed elects, in its first fold: anybody can sign as many descendants of a root
     * of their own as it takes to win.
     */
    private fun electGenesis(
        byId: Map<MessageId, StoredMessage>,
        children: Map<MessageId, List<MessageId>>
    ): GenesisInfo? {
        val candidates = genesisCandidates(byId)
        fun descendantsOf(root: MessageId): Int {
            val seen = HashSet<MessageId>()
            val stack = ArrayDeque<MessageId>()
            seen.add(root)
            stack.add(root)
            while (stack.isNotEmpty()) {
                for (child in children[stack.removeLast()].orEmpty()) {
                    if (seen.add(child)) stack.add(child)
                }
            }
            return seen.size - 1
        }
        return candidates
            .map { it to descendantsOf(it.nodeId) }
            .sortedWith(
                compareByDescending<Pair<GenesisInfo, Int>> { it.second }
                    .thenBy { byId.getValue(it.first.nodeId).payload.createdAt }
                    .thenBy { it.first.nodeId },
            )
            .firstOrNull()
            ?.first
    }

    /** Nodes reachable from the winning root over present edges. */
    private fun reachableFrom(
        byId: Map<MessageId, StoredMessage>,
        children: Map<MessageId, List<MessageId>>,
        genesis: GenesisInfo?,
    ): Set<MessageId> {
        if (genesis == null) return emptySet()
        if (!byId.containsKey(genesis.nodeId)) return emptySet()
        val reachable = HashSet<MessageId>()
        val stack = ArrayDeque<MessageId>()
        reachable.add(genesis.nodeId)
        stack.add(genesis.nodeId)
        while (stack.isNotEmpty()) {
            for (child in children[stack.removeLast()].orEmpty()) {
                if (reachable.add(child)) stack.add(child)
            }
        }
        return reachable
    }

    /**
     * The key of the device that signed the genesis, from its own `AddDevice`. The genesis names that device and its id
     * derives from its key, so no other device can take the place.
     */
    private suspend fun genesisSelfIntroKey(
        order: List<MessageId>,
        byId: Map<MessageId, StoredMessage>,
        genesis: GenesisInfo?,
    ): GenesisKey? {
        if (genesis == null) return null
        val founder = byId.getValue(genesis.nodeId).payload.authorDeviceId
        for (id in order) {
            val payload = byId.getValue(id).payload as? DagPayload.GlobalEvent ?: continue
            val event = runCatching { payload.decodeEvent() }.getOrNull() as? GlobalEventPayload.AddDevice
                ?: continue
            if (payload.authorDeviceId == founder && event.deviceId == founder &&
                cryptoProvider.peerIdFromPublicKey(SigningPublicKey(event.signingPublicKey)) == founder
            ) {
                return GenesisKey(event.deviceId, event.signingPublicKey)
            }
        }
        return null
    }

    /**
     * The device's current signed prekey on the chain, resolved from the node the fold names:
     * the last valid `SetSignedPreKey` (its id derives from the key), else the defining
     * `AddDevice`'s SPK trio. The fold verified the signature either way.
     */
    private suspend fun currentSignedPreKey(dev: FoldDevice, nodes: Map<MessageId, FoldNode>): SignedPreKey? {
        val nodeId = dev.signedPreKeyNodeId ?: return null
        return when (val event = nodes[nodeId]?.event) {
            is GlobalEventPayload.SetSignedPreKey -> {
                val publicKey = EncryptionPublicKey(event.publicKey)
                SignedPreKey(
                    id = cryptoProvider.signedPreKeyIdFromPublicKey(publicKey),
                    deviceId = dev.deviceId,
                    publicKey = publicKey,
                    signature = event.signature,
                )
            }

            is GlobalEventPayload.AddDevice -> SignedPreKey(
                id = SignedPreKeyId(requireNotNull(event.signedPreKeyId)),
                deviceId = dev.deviceId,
                publicKey = EncryptionPublicKey(requireNotNull(event.signedPreKeyPublicKey)),
                signature = requireNotNull(event.signedPreKeySignature),
            )

            else -> error("fold invariant violated: device ${dev.deviceId} SPK node is not an SPK carrier")
        }
    }

    /** The device's offered services, from the node the fold names; none without one. */
    private fun servicesOf(dev: FoldDevice, nodes: Map<MessageId, FoldNode>): List<DeviceService> {
        val nodeId = dev.servicesNodeId ?: return emptyList()
        val event = nodes[nodeId]?.event as? GlobalEventPayload.SetDeviceServices
            ?: error("fold invariant violated: device ${dev.deviceId} services node is not a SetDeviceServices")
        return event.services
    }

    /** The policy file the node the fold names sets; the default without one. */
    private fun networkPolicySourceOf(output: FoldOutput, nodes: Map<MessageId, FoldNode>): NetworkPolicySource {
        val nodeId = output.networkPolicySourceNodeId ?: return NetworkPolicySource.Default
        val event = nodes[nodeId]?.event as? GlobalEventPayload.SetNetworkPolicySource
            ?: error("fold invariant violated: policy source node $nodeId is not a SetNetworkPolicySource")
        return if (event.url.isEmpty()) NetworkPolicySource.Default else NetworkPolicySource.Url(event.url)
    }

    /**
     * The device's push target at commit: the one [FoldDevice.pushTargetNodeId] names, or none when that event
     * cleared it, when it is of a kind this version does not know, or without a push target node.
     */
    private fun committedPushTarget(dev: FoldDevice, nodes: Map<MessageId, FoldNode>): PushTarget? {
        val nodeId = dev.pushTargetNodeId ?: return null
        val event = nodes[nodeId]?.event as? GlobalEventPayload.SetPushTarget
            ?: error("fold invariant violated: device ${dev.deviceId} push target node is not a SetPushTarget")
        return event.target.takeUnless { it is PushTarget.Unknown }
    }

    /** What one account commits from its defining and metadata nodes. */
    private class AccountMaterial(
        val displayName: String,
        val entries: List<MetadataEntry>,
        val media: List<MediaEntry>,
    )

    /**
     * The account's committed profile: from the node [FoldAccount.metadataNodeId] names, the name is that
     * node's "name" entry when present (else [add]'s), the other entries are trimmed to the network text
     * budget, and the media are every entry that carries a ref. Without a metadata node the profile is
     * empty and the name is [add]'s.
     */
    private fun accountMetadataOf(
        acc: FoldAccount,
        add: GlobalEventPayload.AddAccount,
        nodes: Map<MessageId, FoldNode>,
        budgetBytes: Int,
    ): AccountMaterial {
        val nodeId = acc.metadataNodeId ?: return AccountMaterial(add.displayName, emptyList(), emptyList())
        val update = nodes[nodeId]?.event as? GlobalEventPayload.UpdateAccountMetadata
            ?: error("fold invariant violated: account ${acc.accountId} metadata node is not an UpdateAccountMetadata")
        val name = update.entries.firstOrNull { it.key == MetadataBounds.NAME_KEY }?.value
        return AccountMaterial(
            displayName = name ?: add.displayName,
            entries = admittedFields(update.entries, budgetBytes),
            media = update.media.filter { it.ref != null },
        )
    }

    /**
     * Commit as a merge: chain-derived fields from the fold output, tombstones for the
     * invalidated set, local-only columns preserved. Absent-but-untombstoned rows are
     * unverifiable (gaps), never removals.
     */
    private suspend fun commit(
        result: ReplayResult,
        nodes: Map<MessageId, FoldNode>,
        trigger: String,
    ) {
        val output = result.output
        val budget = config.value.metadataBudgetBytes
        val previousBudget = lastCommitBudget
        val budgetChanged = previousBudget != null && previousBudget != budget
        val rewriteAllMetadata = previousBudget == null || budgetChanged
        for ((_, acc) in output.accounts) {
            // Commit material is resolved from the defining node: the core outputs
            // decisions (ids + admin/status), never display data.
            val add = nodes[acc.nodeId]?.event as? GlobalEventPayload.AddAccount
                ?: error("fold invariant violated: account ${acc.accountId} without a defining AddAccount")
            val material = accountMetadataOf(acc, add, nodes, budget)
            identityWriter.upsertChainAccount(
                accountId = acc.accountId,
                accountSigningPublicKey = SigningPublicKey(acc.accountSigningPublicKey),
                role = acc.role,
                status = IdentityStatus.ACTIVE,
                displayName = material.displayName,
            )
            if (rewriteAllMetadata || acc.metadataNodeId != lastCommit?.accounts?.get(acc.accountId)?.metadataNodeId) {
                val subject = MetadataSubject.Account(acc.accountId)
                metadata.replace(
                    subject,
                    RoomId.GLOBAL,
                    material.entries,
                    material.media.map { StoredMediaRef(subject, RoomId.GLOBAL, it.key, requireNotNull(it.ref)) },
                )
            }
        }
        lastCommitBudget = budget
        for ((_, dev) in output.devices) {
            val add = nodes[dev.nodeId]?.event as? GlobalEventPayload.AddDevice
                ?: error("fold invariant violated: device ${dev.deviceId} without a defining AddDevice")
            identityWriter.upsertChainDevice(
                deviceId = dev.deviceId,
                accountId = dev.accountId,
                deviceType = add.deviceType,
                torEndpoint = add.torEndpoint,
                signingPublicKey = SigningPublicKey(add.signingPublicKey),
                encryptionPublicKey = EncryptionPublicKey(add.encryptionPublicKey),
                status = IdentityStatus.ACTIVE,
            )
            currentSignedPreKey(dev, nodes)?.let { identityWriter.setDeviceSignedPreKey(it) }
            // Rewritten only when the defining node moved; a device absent from the last commit is always written,
            // so rows left from before a gap never outlive it.
            val before = lastCommit?.devices?.get(dev.deviceId)
            if (before == null || before.servicesNodeId != dev.servicesNodeId) {
                identityWriter.replaceDeviceServices(dev.deviceId, servicesOf(dev, nodes))
            }
            if (before == null || before.pushTargetNodeId != dev.pushTargetNodeId) {
                identityWriter.setDevicePushTarget(dev.deviceId, committedPushTarget(dev, nodes))
            }
        }
        for (accountId in result.tombstonedAccounts) {
            identityWriter.tombstoneAccount(accountId)
            roomRepository.removeMember(RoomId.GLOBAL, accountId)
        }
        // The tombstone deletes the device's services and push target too.
        for (deviceId in result.tombstonedDevices) {
            identityWriter.tombstoneDevice(deviceId)
        }
        _networkPolicySource.value = networkPolicySourceOf(output, nodes)
        val prev = lastCommit
        if (prev == null && trigger == "boot") {
            for (accountId in output.accounts.keys) {
                roomRepository.upsertMember(RoomId.GLOBAL, accountId, RoomMemberRole.MEMBER)
            }
            lastCommit = output
            AppLog.info(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.GLOBAL_FOLD_COMMITTED,
                message = "Global events fold committed (baseline)",
                fields = mapOf(
                    "trigger" to trigger,
                    "accounts" to output.accounts.size,
                    "devices" to output.devices.size,
                ),
            )
            return
        }
        val baseline = prev ?: FoldOutput(emptyMap(), emptyMap(), null)
        val changes = ArrayList<IdentityStateChange>()
        for ((accountId, acc) in output.accounts) {
            val before = baseline.accounts[accountId]
            if (before == null) {
                changes.add(IdentityStateChange.AccountAdded(accountId))
                if (acc.role.isAdmin) changes.add(IdentityStateChange.AdminGranted(accountId))
                roomRepository.upsertMember(RoomId.GLOBAL, accountId, RoomMemberRole.MEMBER)
            } else if (!before.role.isAdmin && acc.role.isAdmin) {
                changes.add(IdentityStateChange.AdminGranted(accountId))
            } else if (before.role.isAdmin && !acc.role.isAdmin) {
                changes.add(IdentityStateChange.AdminRevoked(accountId))
            }
            if (acc.metadataNodeId != before?.metadataNodeId || (budgetChanged && acc.metadataNodeId != null)) {
                changes.add(IdentityStateChange.AccountMetadataChanged(accountId))
            }
        }
        // Owner handover: the slot moved from one live account to another (the genesis
        // commit from an empty baseline is silent — the owner arrives with the network).
        val beforeOwner = baseline.ownerAccountId
        val afterOwner = output.ownerAccountId
        if (beforeOwner != null && afterOwner != null && beforeOwner != afterOwner) {
            changes.add(IdentityStateChange.OwnerTransferred(beforeOwner, afterOwner))
        }
        for (accountId in baseline.accounts.keys) {
            if (accountId !in output.accounts && accountId in result.tombstonedAccounts) {
                changes.add(IdentityStateChange.AccountRemoved(accountId))
            }
        }
        for ((deviceId, dev) in output.devices) {
            val before = baseline.devices[deviceId]
            if (before == null) {
                changes.add(IdentityStateChange.DeviceAdded(dev.accountId, deviceId))
            }
            if (dev.servicesNodeId != before?.servicesNodeId) {
                changes.add(IdentityStateChange.DeviceServicesChanged(deviceId))
            }
            if (dev.pushTargetNodeId != before?.pushTargetNodeId) {
                changes.add(IdentityStateChange.PushTargetChanged(deviceId))
            }
        }
        for ((deviceId, before) in baseline.devices) {
            if (deviceId !in output.devices && deviceId in result.tombstonedDevices) {
                changes.add(IdentityStateChange.DeviceRemoved(deviceId))
                if (before.servicesNodeId != null) changes.add(IdentityStateChange.DeviceServicesChanged(deviceId))
                if (before.pushTargetNodeId != null) changes.add(IdentityStateChange.PushTargetChanged(deviceId))
            }
        }
        lastCommit = output
        for (change in changes) _stateChanges.emit(change)
        AppLog.info(
            component = LogComponent.ORCHESTRATOR,
            event = LogEvent.GLOBAL_FOLD_COMMITTED,
            message = "Global events fold committed",
            fields = mapOf(
                "trigger" to trigger,
                "accounts" to output.accounts.size,
                "devices" to output.devices.size,
                "changes" to changes.size,
            ),
        )
    }
}
