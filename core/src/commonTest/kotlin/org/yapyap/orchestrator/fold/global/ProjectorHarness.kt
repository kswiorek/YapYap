package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.MetadataRepository
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.accountSignedDeviceBindingBytes
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.NoDerivedRooms
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.uuid.Uuid

internal class TestAccount(
    val accountId: AccountId,
    val signingPublic: ByteArray,
    val signingPrivate: ByteArray,
    val displayName: String,
) {
    val record: AccountIdentity
        get() = AccountIdentity(accountId, displayName, SigningPublicKey(signingPublic))
}

internal class TestDevice(
    val deviceId: PeerId,
    val signingPublic: ByteArray,
    val signingPrivate: ByteArray,
    val encryptionPublic: ByteArray,
    val account: TestAccount,
    val torEndpoint: TorEndpoint,
    val deviceType: DeviceType,
) {
    val record: DeviceIdentity
        get() = DeviceIdentity(deviceId, SigningPublicKey(signingPublic), EncryptionPublicKey(encryptionPublic))
}

internal fun addAccountEvent(account: TestAccount, displayName: String = account.displayName) =
    GlobalEventPayload.AddAccount(account.accountId, account.signingPublic, displayName)

/** An `AddDevice` of [device] to [account]; without [keySignature] the author's own authorship authorises it. */
internal fun addDeviceEvent(account: TestAccount, device: TestDevice, keySignature: ByteArray? = null) =
    GlobalEventPayload.AddDevice(
        accountId = account.accountId,
        deviceId = device.deviceId,
        signingPublicKey = device.signingPublic,
        encryptionPublicKey = device.encryptionPublic,
        torEndpoint = device.torEndpoint,
        deviceType = device.deviceType,
        keySignature = keySignature,
    )

/** [MetadataRepository] that counts the rewrites. */
internal class CountingMetadata(private val real: MetadataRepository) : MetadataRepository by real {
    var replaceCount = 0
        private set

    override suspend fun replace(
        subject: MetadataSubject,
        scopeRoom: RoomId,
        entries: List<MetadataEntry>,
        media: List<StoredMediaRef>,
    ) {
        replaceCount++
        real.replace(subject, scopeRoom, entries, media)
    }
}

/**
 * One device's global projector with real keys, the real DAG engine and the app's real stores. The network starts
 * with [account] and [oldPhone]; [become] switches which device is the local one.
 *
 * Tests advance with `runCurrent()`, never `advanceUntilIdle()`: the projector's jobs live on `backgroundScope`,
 * which `advanceUntilIdle` does not drive.
 */
internal class ProjectorHarness private constructor(
    private val scope: TestScope,
    val crypto: CryptoProvider,
    val account: TestAccount,
    val oldPhone: TestDevice,
) : AutoCloseable {
    val clock = FakeClock(epochSeconds(9_000L))
    private val stores = TestStores(clock)
    val identity = stores.identity
    val messageRepo = stores.messages
    val roomRepo = stores.rooms
    val genesisStore = stores.networkGenesis
    val metadata = CountingMetadata(stores.metadata)
    val pipeline = FakeInboundMessagePipeline()
    val router = RecordingMessageCarrier()
    val seen = mutableListOf<IdentityStateChange>()
    val attachments = RecordingOutgoingAttachments()
    val config = MutableStateFlow(OrchestratorConfig())

    private val identities = FakeIdentities(oldPhone.deviceId, oldPhone.account.accountId)
    private var signingKey = oldPhone.signingPrivate

    private val signer = object : SignatureProvider {
        override suspend fun sign(message: ByteArray): ByteArray = sign(signingKey, message)
        override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean =
            error("not used")

        override suspend fun verifyMessageAuthorship(
            accountId: AccountId,
            authorDeviceId: PeerId,
            signedBytes: ByteArray,
            signature: ByteArray,
        ): Boolean = error("not used")
    }

    // The service's admin fail-fast is out of the way: the fold is what decides who may do what.
    private val identityReader = object : IdentityReader by identity {
        override suspend fun isLocalAccountAdmin(): Boolean = true
    }

    private val engine = DefaultDagEngine(
        messageRepository = messageRepo,
        causalHoldRepository = stores.causalHolds,
        roomRepository = roomRepo,
        derivedRooms = NoDerivedRooms,
        identityReader = identityReader,
        localIdentity = identities,
        signatureProvider = signer,
        cryptoProvider = crypto,
        clock = clock,
    )

    val projector = DefaultGlobalEventProjector(
        dagEngine = engine,
        pipeline = pipeline,
        messageRepository = messageRepo,
        identityReader = identityReader,
        identityWriter = identity,
        localIdentity = identities,
        roomRepository = roomRepo,
        messageCarrier = router,
        cryptoProvider = crypto,
        metadata = metadata,
        config = config,
        mediaPush = MediaPush(attachments, roomRepo, identities),
        genesisStore = genesisStore,
        peerKeyDirectory = identity,
    )

    override fun close() = stores.close()

    /** Starts the projector (boot fold, ingest collector) and records its changes in [seen]. */
    fun start() {
        projector.start(scope.backgroundScope)
        scope.backgroundScope.launch { projector.stateChanges.collect { seen.add(it) } }
    }

    fun become(device: TestDevice) {
        identities.localDeviceId = device.deviceId
        identities.localAccountId = device.account.accountId
        signingKey = device.signingPrivate
    }

    fun tickTo(seconds: Long) = clock.advanceTo(epochSeconds(seconds))

    suspend fun genesis() {
        tickTo(10_000L)
        projector.publishGenesisAccount(
            account = account.record,
            device = oldPhone.record,
            deviceType = oldPhone.deviceType,
            torEndpoint = oldPhone.torEndpoint,
            accountKeySignature = bindingSig(account, oldPhone),
        )
    }

    suspend fun newAccount(name: String): TestAccount = newAccount(crypto, name)

    suspend fun newDevice(account: TestAccount, name: String, deviceType: DeviceType = DeviceType.DESKTOP): TestDevice =
        newDevice(crypto, account, name, deviceType)

    suspend fun sign(privateKey: ByteArray, message: ByteArray): ByteArray =
        crypto.signDetached(SigningPrivateKey(privateKey), message)

    suspend fun bindingSig(account: TestAccount, device: TestDevice): ByteArray = sign(
        account.signingPrivate,
        accountSignedDeviceBindingBytes(
            accountId = account.accountId,
            deviceId = device.deviceId,
            signingPublicKey = device.signingPublic,
            encryptionPublicKey = device.encryptionPublic,
            torEndpoint = device.torEndpoint,
            deviceType = device.deviceType,
        ),
    )

    suspend fun keyedAddEvent(account: TestAccount, device: TestDevice): GlobalEventPayload.AddDevice =
        addDeviceEvent(account, device, bindingSig(account, device))

    /** An invite for a new account's first device, or with no [account] for another device of the local one. */
    suspend fun invite(device: TestDevice, account: TestAccount? = null, signedPreKey: SignedPreKey? = null): Invite =
        Invite(
            account = account?.record,
            device = device.record.copy(signedPreKey = signedPreKey),
            deviceType = device.deviceType,
            torEndpoint = device.torEndpoint,
            sharedSecret = byteArrayOf(0x01),
            accountKeySignature = account?.let { bindingSig(it, device) },
        )

    /** The old phone sponsors a new account with one device, stamped [at] (else the clock stays where it is). */
    suspend fun sponsor(
        name: String,
        grantAdmin: Boolean = false,
        deviceType: DeviceType = DeviceType.DESKTOP,
        signedPreKey: (suspend (TestDevice) -> SignedPreKey)? = null,
        at: Long? = null,
    ): Pair<TestAccount, TestDevice> {
        val account = newAccount(name)
        val device = newDevice(account, "$name-device", deviceType)
        become(oldPhone)
        at?.let { tickTo(it) }
        projector.publishSponsoredNewAccount(invite(device, account, signedPreKey?.invoke(device)), grantAdmin)
        return account to device
    }

    /** The local device adds another device to its own account. */
    suspend fun addOwnDevice(name: String, at: Long): TestDevice {
        val device = newDevice(account, name)
        tickTo(at)
        projector.publishOwnAccountDevice(invite(device))
        return device
    }

    /** A prekey of [device] with the id the invite carries; [rotatedSpk] has the id a rotation derives. */
    suspend fun spk(device: TestDevice): SignedPreKey =
        signedPreKey(device) { SignedPreKeyId("spk-${device.deviceId.id.take(8)}") }

    suspend fun rotatedSpk(device: TestDevice): SignedPreKey =
        signedPreKey(device) { crypto.signedPreKeyIdFromPublicKey(it) }

    private suspend fun signedPreKey(
        device: TestDevice,
        id: suspend (EncryptionPublicKey) -> SignedPreKeyId,
    ): SignedPreKey {
        val publicKey = crypto.generateEncryptionKeyPair().publicKey
        return SignedPreKey(id(publicKey), device.deviceId, publicKey, sign(device.signingPrivate, publicKey.bytes))
    }

    /** A signed control node as [author] would append it; by default on top of the current frontier. */
    suspend fun node(
        author: TestDevice,
        at: Long,
        event: GlobalEventPayload,
        prevIds: List<MessageId>? = null,
        signWith: ByteArray = author.signingPrivate,
    ): DagPayload.GlobalEvent {
        val unsigned = DagPayload.GlobalEvent(
            messageId = MessageId(Uuid.random()),
            senderAccountId = author.account.accountId,
            authorDeviceId = author.deviceId,
            prevIds = prevIds ?: frontier(),
            createdAt = epochSeconds(at),
            eventBytes = event.encode(),
        )
        return unsigned.withSignature(sign(signWith, unsigned.encodeForAuthorSigning()))
    }

    /** [node], stored as a remote insert. */
    suspend fun deliver(
        author: TestDevice,
        at: Long,
        event: GlobalEventPayload,
        prevIds: List<MessageId>? = null,
    ): MessageId = node(author, at, event, prevIds).also { store(it) }.messageId

    /**
     * A node as a newer writer would send it: body version 2 (unreadable here), [inRoom] as its DAG, signed over the
     * received bytes; [typeByte] replaces the node type when given.
     */
    suspend fun newerNode(
        author: TestDevice,
        template: DagPayload,
        inRoom: RoomId = RoomId.GLOBAL,
        typeByte: Byte? = null,
    ): DagPayload {
        val unsigned =
            template.encodeNode(bodyVersion = 2, body = byteArrayOf(9), withSignature = false, inRoom = inRoom)
        if (typeByte != null) unsigned[2] = typeByte
        val signature = sign(author.signingPrivate, unsigned)
        val out = ByteWriter(unsigned.size + signature.size + 8)
        out.writeBytes(unsigned)
        out.writeNullableByteArray(signature)
        return DagPayload.decode(out.toByteArray())
    }

    /** Puts [node] in the store as ingest would, and tells the projector. */
    suspend fun store(node: DagPayload, orphaned: Boolean = false) {
        messageRepo.insert(
            payload = node,
            isOrphaned = orphaned,
            ancestryComplete = !orphaned,
            verificationState = VerificationState.PENDING,
        )
        pipeline.emit(IngestResult.Inserted(node))
    }

    /** Makes the projector fold again over an unchanged store. */
    suspend fun refold() = store(messageRepo.findAllInRoom(RoomId.GLOBAL).first().payload)

    suspend fun frontier(): List<MessageId> =
        messageRepo.findRoomFrontier(RoomId.GLOBAL).map { it.payload.messageId }

    suspend fun rootId(): MessageId =
        messageRepo.findAllInRoom(RoomId.GLOBAL).first { it.payload.prevIds.isEmpty() }.payload.messageId

    suspend fun nodeCount(): Int = messageRepo.findAllInRoom(RoomId.GLOBAL).size

    suspend fun verdictOf(messageId: MessageId): VerificationState? =
        messageRepo.findById(messageId)?.verificationState

    suspend fun verdicts(): Map<MessageId, VerificationState> =
        messageRepo.findAllInRoom(RoomId.GLOBAL).associate { it.payload.messageId to it.verificationState }

    /** The stored control nodes whose event is an [E] that matches. */
    suspend inline fun <reified E : GlobalEventPayload> nodesOf(
        matching: (E) -> Boolean = { true },
    ): List<DagPayload.GlobalEvent> =
        messageRepo.findAllInRoom(RoomId.GLOBAL)
            .mapNotNull { it.payload as? DagPayload.GlobalEvent }
            .filter { node -> (node.decodeEvent() as? E)?.let(matching) == true }

    /** This device booting with its log and the network it holds to, and nothing else. */
    suspend fun reboot(): ProjectorHarness {
        val rebooted = copyOf(this)
        for (row in messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            rebooted.messageRepo.insert(row.payload, row.isOrphaned, row.ancestryComplete, VerificationState.PENDING)
        }
        genesisStore.pinned()?.let { rebooted.genesisStore.pin(it) }
        rebooted.start()
        return rebooted
    }

    companion object {
        /** The same device with an empty store, not started. */
        fun copyOf(h: ProjectorHarness) = ProjectorHarness(h.scope, h.crypto, h.account, h.oldPhone)

        /** A network not yet created: nothing stored, the projector not started. */
        suspend fun create(scope: TestScope, crypto: CryptoProvider = DefaultCryptoProvider()): ProjectorHarness {
            val account = newAccount(crypto, "genesis-user")
            return ProjectorHarness(scope, crypto, account, newDevice(crypto, account, "old-phone"))
        }

        private suspend fun newAccount(crypto: CryptoProvider, name: String): TestAccount {
            val keys = crypto.generateSigningKeyPair()
            return TestAccount(
                accountId = crypto.accountIdFromPublicKey(keys.publicKey),
                signingPublic = keys.publicKey.bytes,
                signingPrivate = keys.privateKey.bytes,
                displayName = name,
            )
        }

        private suspend fun newDevice(
            crypto: CryptoProvider,
            account: TestAccount,
            name: String,
            deviceType: DeviceType = DeviceType.DESKTOP,
        ): TestDevice {
            val signing = crypto.generateSigningKeyPair()
            val encryption = crypto.generateEncryptionKeyPair()
            return TestDevice(
                deviceId = crypto.peerIdFromPublicKey(signing.publicKey),
                signingPublic = signing.publicKey.bytes,
                signingPrivate = signing.privateKey.bytes,
                encryptionPublic = encryption.publicKey.bytes,
                account = account,
                torEndpoint = TorEndpoint("$name.onion"),
                deviceType = deviceType,
            )
        }
    }
}
