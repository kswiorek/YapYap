package org.yapyap.orchestrator.fold.global

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.DefaultDagEngine
import org.yapyap.orchestrator.dag.IngestResult
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.file.MediaPush
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.ByteWriter
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.Invite
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MediaRef
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.accountSignedDeviceBindingBytes
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.DeviceRouteStore
import org.yapyap.testfixtures.FakeCausalHoldRepository
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.FakeMetadataRepository
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.InMemoryIdentityStore
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.NoDirectRooms
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.RecordingOutgoingAttachments
import org.yapyap.testfixtures.TestIdentityStack
import org.yapyap.testfixtures.epochSeconds
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

private class TestAccount(
    val accountId: AccountId,
    val signingPublic: ByteArray,
    val signingPrivate: ByteArray,
    val displayName: String,
)

private class TestDevice(
    val deviceId: PeerId,
    val signingPublic: ByteArray,
    val signingPrivate: ByteArray,
    val encryptionPublic: ByteArray,
    val account: TestAccount,
    val torEndpoint: TorEndpoint,
    val deviceType: DeviceType = DeviceType.DESKTOP,
)

private suspend fun newAccount(crypto: CryptoProvider, displayName: String): TestAccount {
    val keys = crypto.generateSigningKeyPair()
    return TestAccount(
        accountId = crypto.accountIdFromPublicKey(keys.publicKey),
        signingPublic = keys.publicKey.bytes,
        signingPrivate = keys.privateKey.bytes,
        displayName = displayName,
    )
}

private suspend fun newDevice(
    crypto: CryptoProvider,
    account: TestAccount,
    onion: String,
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
        torEndpoint = TorEndpoint("$onion.onion"),
        deviceType = deviceType,
    )
}

private fun toAccountRecord(account: TestAccount): AccountIdentity =
    AccountIdentity(
        accountId = account.accountId,
        displayName = account.displayName,
        signingKey = SigningPublicKey(account.signingPublic),
    )

private fun toDeviceRecord(device: TestDevice): DeviceIdentity =
    DeviceIdentity(
        deviceId = device.deviceId,
        signingKey = SigningPublicKey(device.signingPublic),
        encryptionKey = EncryptionPublicKey(device.encryptionPublic),
    )

private suspend fun bindingSig(crypto: CryptoProvider, account: TestAccount, device: TestDevice): ByteArray =
    crypto.signDetached(
        SigningPrivateKey(account.signingPrivate),
        accountSignedDeviceBindingBytes(
            accountId = account.accountId,
            deviceId = device.deviceId,
            signingPublicKey = device.signingPublic,
            encryptionPublicKey = device.encryptionPublic,
            torEndpoint = device.torEndpoint,
            deviceType = device.deviceType,
        ),
    )

private suspend fun globalNode(
    crypto: CryptoProvider,
    author: TestDevice,
    prevIds: List<MessageId>,
    createdAt: Instant,
    event: GlobalEventPayload,
    signWith: ByteArray = author.signingPrivate,
): DagPayload.GlobalEvent {
    val unsigned = DagPayload.GlobalEvent(
        messageId = MessageId(Uuid.random()),
        senderAccountId = author.account.accountId,
        authorDeviceId = author.deviceId,
        prevIds = prevIds,
        createdAt = createdAt,
        eventBytes = event.encode(),
    )
    return unsigned.withSignature(crypto.signDetached(SigningPrivateKey(signWith), unsigned.encodeForAuthorSigning()))
}

/**
 * A node as a newer writer would send it: body version 2 (unreadable here), [inRoom] as its DAG, signed over the
 * received bytes; [typeByte] replaces the node type when given.
 */
private suspend fun newerNode(
    crypto: CryptoProvider,
    author: TestDevice,
    template: DagPayload,
    inRoom: RoomId,
    typeByte: Byte? = null,
): DagPayload {
    val unsigned = template.encodeNode(bodyVersion = 2, body = byteArrayOf(9), withSignature = false, inRoom = inRoom)
    if (typeByte != null) unsigned[2] = typeByte
    val signature = crypto.signDetached(SigningPrivateKey(author.signingPrivate), unsigned)
    val out = ByteWriter(unsigned.size + signature.size + 8)
    out.writeBytes(unsigned)
    out.writeNullableByteArray(signature)
    return DagPayload.decode(out.toByteArray())
}

private fun addAccountEvent(account: TestAccount): GlobalEventPayload.AddAccount =
    GlobalEventPayload.AddAccount(account.accountId, account.signingPublic, account.displayName)

private fun addDeviceBranch1(account: TestAccount, device: TestDevice): GlobalEventPayload.AddDevice =
    GlobalEventPayload.AddDevice(
        accountId = account.accountId,
        deviceId = device.deviceId,
        signingPublicKey = device.signingPublic,
        encryptionPublicKey = device.encryptionPublic,
        torEndpoint = device.torEndpoint,
        deviceType = device.deviceType,
        keySignature = null,
    )

private suspend fun addDeviceKeyed(
    crypto: CryptoProvider,
    account: TestAccount,
    device: TestDevice,
): GlobalEventPayload.AddDevice =
    GlobalEventPayload.AddDevice(
        accountId = account.accountId,
        deviceId = device.deviceId,
        signingPublicKey = device.signingPublic,
        encryptionPublicKey = device.encryptionPublic,
        torEndpoint = device.torEndpoint,
        deviceType = device.deviceType,
        keySignature = bindingSig(crypto, account, device),
    )

private fun inviteFor(device: TestDevice, account: TestAccount? = null, keySig: ByteArray? = null): Invite =
    Invite(
        account = account?.let { toAccountRecord(it) },
        device = toDeviceRecord(device),
        deviceType = device.deviceType,
        torEndpoint = device.torEndpoint,
        sharedSecret = byteArrayOf(0x01),
        accountKeySignature = keySig,
    )

private class KeyedSignatureProvider(
    private val crypto: CryptoProvider,
) : SignatureProvider {
    lateinit var privateKey: ByteArray
    override suspend fun sign(message: ByteArray): ByteArray =
        crypto.signDetached(SigningPrivateKey(privateKey), message)
    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean =
        error("not used")

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = error("not used")
}

private class TestIdentities : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    lateinit var account: TestAccount
    lateinit var device: TestDevice
    var admin: Boolean = false

    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = toDeviceRecord(device)
    override suspend fun getLocalAccountIdentity(): AccountIdentity = toAccountRecord(account)
    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? = IdentityStatus.ACTIVE
    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? = error("not used")
    suspend fun isLocalAccountAdmin(): Boolean = admin
    suspend fun isLocalAccountOwner(): Boolean = false
    override suspend fun localDeviceSigningKey(): SigningPrivateKey = error("not used")

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = error("not used")
    override suspend fun localAccountSigningKey(): SigningPrivateKey = error("not used")
    override suspend fun getLocalDeviceId(): PeerId = device.deviceId
    override suspend fun getLocalAccountId(): AccountId = account.accountId
    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity = error("not used")
    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? = error("not used")
    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> = error("not used")
    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? = error("not used")
    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) = error("not used")
    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle =
        error("not used")

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        error("not used")

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? = error("not used")

    suspend fun getAllPeers(): List<PeerId> = error("not used")

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }


    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = null
    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = emptyList()
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = null
}

private class RecordingProjectorRouter : NoopMessageCarrier() {
    val sent = mutableListOf<Pair<AccountId, DagPayload>>()

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakeOnOffline: Boolean,
    ): AccountPushReport {
        sent.add(target to payload)
        return AccountPushReport(devicesTotal = 0, devicesQueued = 0, devicesDeferred = 0, devicesFailed = 0)
    }
}

private class Harness(
    val crypto: CryptoProvider,
    val account: TestAccount,
    val oldPhone: TestDevice,
) {
    val messageRepo = FakeMessageRepository()
    val roomRepo = FakeRoomRepository()
    val identityRepo = InMemoryIdentityStore()
    val pipeline = FakeInboundMessagePipeline()
    val router = RecordingProjectorRouter()
    val clock = FakeClock(epochSeconds(9_000L))
    val seen = mutableListOf<IdentityStateChange>()
    val metadata = FakeMetadataRepository()
    val attachments = RecordingOutgoingAttachments()
    val config = MutableStateFlow(OrchestratorConfig())

    val identities = TestIdentities()
    private val signer = KeyedSignatureProvider(crypto)

    // The admin flag is driven by the test (identities.admin); everything else reads the repo.
    private val identityReader = object : IdentityReader by identityRepo {
        override suspend fun isLocalAccountAdmin(): Boolean = identities.admin
    }
    private val engine = DefaultDagEngine(
        messageRepository = messageRepo,
        causalHoldRepository = FakeCausalHoldRepository(messageRepo),
        roomRepository = roomRepo,
        directRooms = NoDirectRooms,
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
        identityWriter = identityRepo,
        localIdentity = identities,
        roomRepository = roomRepo,
        messageCarrier = router,
        cryptoProvider = crypto,
        metadata = metadata,
        config = config,
        mediaPush = MediaPush(attachments, roomRepo, identities),
    )

    init {
        become(oldPhone, admin = false)
    }

    fun become(device: TestDevice, admin: Boolean) {
        identities.account = device.account
        identities.device = device
        identities.admin = admin
        signer.privateKey = device.signingPrivate
    }

    /**
     * Starts the projector jobs (boot fold, ingest collector) and the `seen` collector on
     * `backgroundScope` — infinite collectors must live there, otherwise `runTest` fails
     * with `UncompletedCoroutinesError` at teardown.
     *
     * Drive discipline: the tests advance with `runCurrent()`, never `advanceUntilIdle()`.
     * `advanceUntilIdle` stops once only background work remains (it never drives
     * `backgroundScope` tasks), which would leave the boot fold, the ingest-collector folds
     * and the `seen` collector unscheduled: stored nodes would stay PENDING and early
     * emissions would be lost. `runCurrent` drains everything queued (foreground and
     * background, including cascades) without advancing virtual time — and no path under
     * test uses real delays, so nothing else is needed.
     */
    fun startIn(scope: CoroutineScope) {
        projector.start(scope)
        scope.launch { projector.stateChanges.collect { seen.add(it) } }
    }

    fun tickTo(seconds: Long) {
        clock.advanceTo(epochSeconds(seconds))
    }

    suspend fun genesis() {
        tickTo(10_000L)
        projector.publishGenesisAccount(
            account = toAccountRecord(account),
            device = toDeviceRecord(oldPhone),
            deviceType = oldPhone.deviceType,
            torEndpoint = oldPhone.torEndpoint,
            accountKeySignature = bindingSig(crypto, account, oldPhone),
        )
    }

    suspend fun store(node: DagPayload, orphaned: Boolean = false) {
        messageRepo.insert(
            payload = node,
            isOrphaned = orphaned,
            ancestryComplete = !orphaned,
            verificationState = VerificationState.PENDING,
        )
        pipeline.emit(IngestResult.Inserted(node))
    }

    suspend fun frontier(): List<MessageId> =
        messageRepo.findRoomFrontier(RoomId.GLOBAL).map { it.payload.messageId }

    suspend fun rootId(): MessageId =
        messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { it.payload.prevIds.isEmpty() }.payload.messageId

    suspend fun verdictOf(messageId: MessageId): VerificationState? =
        messageRepo.findById(messageId)?.verificationState

    suspend fun secondAdminAccount(): Pair<TestAccount, TestDevice> {
        val account = newAccount(crypto, "admin-b")
        val device = newDevice(crypto, account, "device-b")
        become(oldPhone, admin = true)
        tickTo(11_000L)
        projector.publishSponsoredNewAccount(
            inviteFor(device, account, bindingSig(crypto, account, device)),
            grantAdmin = true,
        )
        return account to device
    }

    /**
     * Sponsors a plain member account (ACTIVE account + ACTIVE device, no admin).
     * Resets the harness signer to the old phone; the caller owns the clock (tick
     * before calling — the append stamps `clock.now()`).
     */
    suspend fun sponsoredMember(name: String, deviceType: DeviceType = DeviceType.DESKTOP): Pair<TestAccount, TestDevice> {
        val account = newAccount(crypto, name)
        val device = newDevice(crypto, account, "$name-device", deviceType)
        become(oldPhone, admin = true)
        projector.publishSponsoredNewAccount(
            inviteFor(device, account, bindingSig(crypto, account, device)),
            grantAdmin = false,
        )
        return account to device
    }

    suspend fun removeAccountNodes(target: AccountId): List<MessageId> =
        messageRepo.findAllInRoom(RoomId.GLOBAL).mapNotNull { row ->
            val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
            if (event is GlobalEventPayload.RemoveAccount && event.targetAccountId == target) {
                row.payload.messageId
            } else {
                null
            }
        }

    suspend fun publishMetadata(
        entries: List<MetadataEntry>,
        media: List<MediaEntry> = emptyList(),
        at: Long = 11_000L,
    ) {
        become(oldPhone, admin = false)
        tickTo(at)
        projector.publishUpdateAccountMetadata(entries, media)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultGlobalEventProjectorTest {

    private suspend fun newHarness(): Harness {
        val crypto = DefaultCryptoProvider()
        val account = newAccount(crypto, "genesis-user")
        val oldPhone = newDevice(crypto, account, "old-phone")
        return Harness(crypto, account, oldPhone)
    }

    @Test
    fun genesis_publish_bootstraps_network() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        runCurrent()

        h.genesis()
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountAdmin(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identityRepo.getOwnerAccountId())
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertContains(h.seen, IdentityStateChange.AccountAdded(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(h.account.accountId))
        // The owner arrives with the network: no handover, no OwnerTransferred.
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertContains(h.seen, IdentityStateChange.DeviceAdded(h.account.accountId, h.oldPhone.deviceId))
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            assertEquals(VerificationState.VERIFIED, row.verificationState)
        }
    }

    @Test
    fun deviceAddedAt_isTheTimeOfItsAddDevice() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        runCurrent()
        assertNull(h.projector.deviceAddedAt(h.oldPhone.deviceId))

        h.genesis()
        runCurrent()

        val added = h.messageRepo.findAllInRoom(RoomId.GLOBAL).map { it.payload as DagPayload.GlobalEvent }
            .single { it.decodeEvent() is GlobalEventPayload.AddDevice }
        assertEquals(added.createdAt, h.projector.deviceAddedAt(h.oldPhone.deviceId))
    }

    @Test
    fun publish_unconfirmedDevice_isRefusedAndAppendsNothing() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        runCurrent()

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        assertFailsWith<DagException.LocalDeviceUnconfirmed> {
            h.projector.publishSponsoredNewAccount(
                inviteFor(newcomer, newcomerAccount, bindingSig(h.crypto, newcomerAccount, newcomer)),
                grantAdmin = false,
            )
        }

        assertTrue(h.messageRepo.findAllInRoom(RoomId.GLOBAL).isEmpty())
        assertTrue(h.router.sent.isEmpty())
    }

    @Test
    fun sponsored_new_account_with_grant() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.become(h.oldPhone, admin = true)

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(newcomer, newcomerAccount, bindingSig(h.crypto, newcomerAccount, newcomer)),
            grantAdmin = true,
        )
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(newcomerAccount.accountId))
        assertTrue(h.identityRepo.isAccountAdmin(newcomerAccount.accountId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(newcomer.deviceId))
        assertContains(h.seen, IdentityStateChange.AccountAdded(newcomerAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(newcomerAccount.accountId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(newcomerAccount.accountId, newcomer.deviceId),
        )
    }

    private suspend fun spkFor(crypto: CryptoProvider, device: TestDevice): SignedPreKey {
        val spk = crypto.generateEncryptionKeyPair()
        return SignedPreKey(
            id = SignedPreKeyId("spk-${device.deviceId.id.take(8)}"),
            deviceId = device.deviceId,
            publicKey = spk.publicKey,
            signature = crypto.signDetached(SigningPrivateKey(device.signingPrivate), spk.publicKey.bytes)
        )
    }

    private fun inviteWithSpk(
        device: TestDevice,
        account: TestAccount,
        spk: SignedPreKey,
        accountKeySignature: ByteArray,
    ): Invite = Invite(
        account = toAccountRecord(account),
        device = toDeviceRecord(device).copy(signedPreKey = spk),
        deviceType = device.deviceType,
        torEndpoint = device.torEndpoint,
        sharedSecret = byteArrayOf(0x01),
        accountKeySignature = accountKeySignature,
    )

    @Test
    fun sponsored_new_account_advertised_spk_enables_e2ee() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        val spk = spkFor(h.crypto, newcomer)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteWithSpk(newcomer, newcomerAccount, spk, bindingSig(h.crypto, newcomerAccount, newcomer)),
            grantAdmin = false,
        )
        runCurrent()

        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(newcomerAccount.accountId, newcomer.deviceId),
        )
        val stored = h.identityRepo.getActiveSignedPreKeyForDevice(newcomer.deviceId)
        assertNotNull(stored)
        assertEquals(spk.id, stored.id)
        assertEquals(spk.publicKey, stored.publicKey)
        val resolver = TestIdentityStack(h.crypto, h.identityRepo, InMemoryKeyStore())
        val remote = resolver.resolvePeerPreKeyBundle(newcomer.deviceId)
        assertEquals(EncryptionPublicKey(newcomer.encryptionPublic), remote.identityKey)
        assertEquals(spk.publicKey, remote.signedPreKey.publicKey)
        assertEquals(spk.id, remote.signedPreKey.id)
    }

    @Test
    fun sponsored_new_account_with_tampered_spk_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        val genuine = spkFor(h.crypto, newcomer)
        val spk = SignedPreKey(
            id = genuine.id,
            deviceId = genuine.deviceId,
            publicKey = genuine.publicKey,
            signature = genuine.signature.copyOf().also {
                it[0] = (it[0].toInt() xor 0xff).toByte()
            },
        )
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteWithSpk(newcomer, newcomerAccount, spk, bindingSig(h.crypto, newcomerAccount, newcomer)),
            grantAdmin = false,
        )
        runCurrent()

        // The account half still lands (valid AddAccount); only the device add is ignored.
        assertContains(h.seen, IdentityStateChange.AccountAdded(newcomerAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == newcomer.deviceId })
        assertNull(h.identityRepo.getDeviceStatus(newcomer.deviceId))
        assertNull(h.identityRepo.getActiveSignedPreKeyForDevice(newcomer.deviceId))
    }

    @Test
    fun rotation_ban_keeps_synced_siblings() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val pc = newDevice(h.crypto, h.account, "pc")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(pc))
        val newPhone = newDevice(h.crypto, h.account, "new-phone")
        h.tickTo(12_000L)
        h.projector.publishOwnAccountDevice(inviteFor(newPhone))
        runCurrent()

        assertEquals(
            listOf(pc.deviceId, newPhone.deviceId).sortedBy { it.id },
            h.projector.activeDevicesAddedBy(h.oldPhone.deviceId),
        )

        h.become(newPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(pc.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(newPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(h.oldPhone.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertEquals(
            listOf(pc.deviceId, newPhone.deviceId).sortedBy { it.id },
            h.projector.activeDevicesAddedBy(h.oldPhone.deviceId),
        )
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            assertEquals(VerificationState.VERIFIED, row.verificationState, "node ${row.payload.messageId}")
        }
    }

    @Test
    fun post_ban_backdated_add_is_cut() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val root = h.rootId()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = newDevice(h.crypto, h.account, "evil")
        val forged = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(root),
            createdAt = epochSeconds(10_500L),
            event = addDeviceBranch1(h.account, evil),
        )
        h.store(forged)
        runCurrent()

        // Cut adds are ignored (authentic, stored VERIFIED) and project as tombstones.
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(evil.deviceId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == evil.deviceId })
    }

    @Test
    fun backdated_add_cascade_through_intermediate() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val root = h.rootId()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = newDevice(h.crypto, h.account, "evil")
        val evilAdd = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(root),
            createdAt = epochSeconds(10_500L),
            event = addDeviceBranch1(h.account, evil),
        )
        h.store(evilAdd)
        val puppet = newDevice(h.crypto, h.account, "puppet")
        val puppetAdd = globalNode(
            crypto = h.crypto,
            author = evil,
            prevIds = listOf(root),
            createdAt = epochSeconds(10_600L),
            event = addDeviceBranch1(h.account, puppet),
        )
        h.store(puppetAdd)
        runCurrent()

        // The cut puppet never enters shadow state, so its own add has an unresolvable
        // author — transitivity via PENDING, not via rejection.
        assertEquals(VerificationState.VERIFIED, h.verdictOf(evilAdd.messageId))
        assertEquals(VerificationState.PENDING, h.verdictOf(puppetAdd.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(evil.deviceId))
        assertNull(h.identityRepo.getDeviceIdentity(puppet.deviceId))
    }

    @Test
    fun concurrent_with_ban_add_is_cut() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        // Created after the ban but chained off the pre-ban frontier: unsynced at ban time.
        val late = newDevice(h.crypto, h.account, "late")
        val lateAdd = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(13_500L),
            event = addDeviceBranch1(h.account, late),
        )
        h.store(lateAdd)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(lateAdd.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(late.deviceId))
    }

    @Test
    fun self_removal_cuts_backdated_add() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val root = h.rootId()

        val pc = newDevice(h.crypto, h.account, "pc")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(pc))
        runCurrent()

        // Discarded-phone flow: the old phone signs itself out; a later thief backdates an add.
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val evil = newDevice(h.crypto, h.account, "evil")
        val forged = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(root),
            createdAt = epochSeconds(10_500L),
            event = addDeviceBranch1(h.account, evil),
        )
        h.store(forged)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(evil.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(pc.deviceId))
    }

    @Test
    fun duplicate_remove_first_in_canonical_order_defines_cut() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val root = h.rootId()

        val pc = newDevice(h.crypto, h.account, "pc")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(pc))
        val tablet = newDevice(h.crypto, h.account, "tablet")
        h.store(
            globalNode(
                crypto = h.crypto,
                author = pc,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_500L),
                event = addDeviceBranch1(h.account, tablet),
            ),
        )
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(tablet.deviceId))

        // Minimal-ancestry ban sorts first: it defines the cut even though the tablet's add
        // sits inside the later full-frontier ban's ancestry.
        val ban1 = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(root),
            createdAt = epochSeconds(11_800L),
            event = GlobalEventPayload.RemoveDevice(pc.deviceId),
        )
        h.store(ban1)
        h.tickTo(12_000L)
        h.projector.publishRemoveDevice(pc.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(pc.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(ban1.messageId))
        val tabletAddId = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { row ->
                val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
                event is GlobalEventPayload.AddDevice && event.deviceId == tablet.deviceId
            }.payload.messageId
        assertEquals(VerificationState.VERIFIED, h.verdictOf(tabletAddId))
        // The tablet committed ACTIVE before the ban landed, then reversed into the tombstone.
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(tablet.deviceId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(h.account.accountId, tablet.deviceId),
        )
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(tablet.deviceId))
    }

    @Test
    fun parked_orphan_at_ban_time_is_cut_and_flips_on_closure() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // The add references a parent the banner never synced: parked outside the frontier.
        val missingParent = MessageId(Uuid.random())
        val parked = newDevice(h.crypto, h.account, "parked")
        val parkedAdd = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(missingParent),
            createdAt = epochSeconds(12_500L),
            event = addDeviceBranch1(h.account, parked),
        )
        h.store(parkedAdd, orphaned = true)

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        // Provisional while the gap is open: no tombstone, no retraction.
        assertEquals(VerificationState.PENDING, h.verdictOf(parkedAdd.messageId))
        assertNull(h.identityRepo.getDeviceStatus(parked.deviceId))

        // The gap closes onto a forged parent (wrong payload type in the control room):
        // the parent is REJECTED and poisons its structural descendants — the parked add
        // stays PENDING (never folds), with no tombstone and no DeviceAdded.
        val lateParent = DagPayload.Text(
            messageId = missingParent,
            roomId = RoomId.GLOBAL,
            senderAccountId = h.account.accountId,
            authorDeviceId = h.oldPhone.deviceId,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_400L),
            text = "late parent",
        )
        h.store(lateParent)
        h.messageRepo.updateOrphanedFlag(parkedAdd.messageId, isOrphaned = false)
        h.messageRepo.updateAncestryComplete(parkedAdd.messageId, complete = true)
        runCurrent()

        assertEquals(VerificationState.REJECTED, h.verdictOf(lateParent.messageId))
        assertEquals(VerificationState.PENDING, h.verdictOf(parkedAdd.messageId))
        assertNull(h.identityRepo.getDeviceStatus(parked.deviceId))
        assertTrue(h.seen.none { it is IdentityStateChange.DeviceAdded && it.deviceId == parked.deviceId })
    }

    @Test
    fun cascade_ban_kills_survivor_second_remove_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Puppet synced pre-ban: survives the ban (accepted residual), stays visible.
        val puppet = newDevice(h.crypto, h.account, "puppet")
        h.store(
            globalNode(
                crypto = h.crypto,
                author = h.oldPhone,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_000L),
                event = addDeviceBranch1(h.account, puppet),
            ),
        )
        val newPhone = newDevice(h.crypto, h.account, "new-phone")
        h.tickTo(12_000L)
        h.projector.publishOwnAccountDevice(inviteFor(newPhone))
        h.become(newPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(puppet.deviceId))
        assertContains(h.projector.activeDevicesAddedBy(h.oldPhone.deviceId), puppet.deviceId)

        // Cascade: killing the survivor requires its own RemoveDevice.
        h.tickTo(14_000L)
        h.projector.publishRemoveDevice(puppet.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(puppet.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(puppet.deviceId))

        // A second RemoveDevice for the already-banned phone changes nothing.
        val seenCount = h.seen.size
        h.tickTo(15_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(seenCount, h.seen.size)
    }

    @Test
    fun forged_root_is_denied_admin() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Second root for a fresh account: unreachable from the winning root, so it and
        // its private branch stay PENDING — never folded, never admin. Honest post-forgery
        // events chaining off the full frontier (both roots) still fold normally.
        val attackerAccount = newAccount(h.crypto, "attacker-net")
        val forgedRoot = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = emptyList(),
            createdAt = epochSeconds(10_500L),
            event = addAccountEvent(attackerAccount),
        )
        h.store(forgedRoot)
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(forgedRoot.messageId))
        assertNull(h.identityRepo.getAccountStatus(attackerAccount.accountId))
        assertFalse(h.identityRepo.isAccountAdmin(attackerAccount.accountId))
        assertTrue(h.identityRepo.isAccountAdmin(h.account.accountId))
    }

    @Test
    fun forged_same_account_root_is_preempted() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Same-account root with a forged earliest timestamp sorts first, but it is
        // unreachable from the winning root — generic PENDING, and the true root preempts
        // the duplicate regardless.
        val forgedRoot = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            event = addAccountEvent(h.account),
        )
        h.store(forgedRoot)
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(forgedRoot.messageId))
        assertTrue(h.identityRepo.isAccountAdmin(h.account.accountId))
        assertEquals("genesis-user", h.identityRepo.getAccountIdentity(h.account.accountId)?.displayName)
    }

    @Test
    fun device_id_derivation_mismatch_is_rejected() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Attacker keys for a victim device_id: the derivation assertion kills the hijack.
        val attackerKeys = h.crypto.generateSigningKeyPair()
        val victimId = PeerId("victim-device-id")
        val hijack = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_000L),
            event = GlobalEventPayload.AddDevice(
                accountId = h.account.accountId,
                deviceId = victimId,
                signingPublicKey = attackerKeys.publicKey.bytes,
                encryptionPublicKey = h.crypto.generateEncryptionKeyPair().publicKey.bytes,
                torEndpoint = TorEndpoint("hijack.onion"),
                deviceType = DeviceType.DESKTOP,
                keySignature = null,
            ),
        )
        h.store(hijack)
        runCurrent()

        assertEquals(VerificationState.REJECTED, h.verdictOf(hijack.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(victimId))
    }

    @Test
    fun non_admin_grant_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val plainAccount = newAccount(h.crypto, "plain")
        val plainDevice = newDevice(h.crypto, plainAccount, "plain-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(plainDevice, plainAccount, bindingSig(h.crypto, plainAccount, plainDevice)),
            grantAdmin = false,
        )
        runCurrent()

        val grant = globalNode(
            crypto = h.crypto,
            author = plainDevice,
            prevIds = h.frontier(),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.GrantAdmin(h.account.accountId),
        )
        h.store(grant)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(grant.messageId))
        assertFalse(h.identityRepo.isAccountAdmin(plainAccount.accountId))
    }

    @Test
    fun branch1_add_to_other_account_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val otherAccount = newAccount(h.crypto, "other")
        val otherDevice = newDevice(h.crypto, otherAccount, "other-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(otherDevice, otherAccount, bindingSig(h.crypto, otherAccount, otherDevice)),
            grantAdmin = false,
        )
        runCurrent()

        val intruder = newDevice(h.crypto, h.account, "intruder")
        val crossAdd = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(12_000L),
            event = addDeviceBranch1(otherAccount, intruder),
        )
        h.store(crossAdd)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(crossAdd.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(intruder.deviceId))
    }

    @Test
    fun tombstoned_author_post_removal_event_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        val lateGrant = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(13_500L),
            event = GlobalEventPayload.GrantAdmin(h.account.accountId),
        )
        h.store(lateGrant)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(lateGrant.messageId))
    }

    @Test
    fun duplicate_device_and_account_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val pc = newDevice(h.crypto, h.account, "pc")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(pc))
        runCurrent()

        val dupDevice = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(12_000L),
            event = addDeviceBranch1(h.account, pc),
        )
        h.store(dupDevice)
        val dupAccount = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(12_100L),
            event = addAccountEvent(h.account),
        )
        h.store(dupAccount)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(dupDevice.messageId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(dupAccount.messageId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(pc.deviceId))
    }

    @Test
    fun account_key_add_for_banned_account_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val doomedAccount = newAccount(h.crypto, "doomed")
        val doomedDevice = newDevice(h.crypto, doomedAccount, "doomed-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(doomedDevice, doomedAccount, bindingSig(h.crypto, doomedAccount, doomedDevice)),
            grantAdmin = false,
        )
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(doomedAccount.accountId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getAccountStatus(doomedAccount.accountId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(doomedDevice.deviceId))

        // Leaked recovery key relayed backdated: rule 2 kills it at every position.
        val relayAdd = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = addDeviceKeyed(h.crypto, doomedAccount, newDevice(h.crypto, doomedAccount, "ghost")),
        )
        h.store(relayAdd)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(relayAdd.messageId))
    }

    @Test
    fun remove_account_tombstones_devices_and_membership() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val leavingAccount = newAccount(h.crypto, "leaving")
        val leavingDevice = newDevice(h.crypto, leavingAccount, "leaving-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(leavingDevice, leavingAccount, bindingSig(h.crypto, leavingAccount, leavingDevice)),
            grantAdmin = false,
        )
        runCurrent()
        assertEquals(
            listOf(h.account.accountId, leavingAccount.accountId).sortedBy { it.id },
            h.roomRepo.membersOfRoom(RoomId.GLOBAL).sortedBy { it.id })

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(leavingAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getAccountStatus(leavingAccount.accountId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(leavingDevice.deviceId))
        assertEquals(listOf(h.account.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
        assertContains(h.seen, IdentityStateChange.AccountRemoved(leavingAccount.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(leavingDevice.deviceId))
    }

    @Test
    fun concurrent_grant_revoke_siblings_resolve_deterministically() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val subjectAccount = newAccount(h.crypto, "subject")
        val subjectDevice = newDevice(h.crypto, subjectAccount, "subject-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(subjectDevice, subjectAccount, bindingSig(h.crypto, subjectAccount, subjectDevice)),
            grantAdmin = false,
        )
        runCurrent()

        val frontier = h.frontier()
        h.store(
            globalNode(
                crypto = h.crypto,
                author = h.oldPhone,
                prevIds = frontier,
                createdAt = epochSeconds(12_000L),
                event = GlobalEventPayload.GrantAdmin(subjectAccount.accountId),
            ),
        )
        // Fold the grant on its own: the assertions below require the grant to commit
        // (emitting AdminGranted) before the revoke lands — a single fold over both
        // siblings would net to zero with no intermediate emission.
        runCurrent()
        val revoke = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = frontier,
            createdAt = epochSeconds(12_100L),
            event = GlobalEventPayload.RemoveAdmin(subjectAccount.accountId),
        )
        h.store(revoke)
        runCurrent()

        assertFalse(h.identityRepo.isAccountAdmin(subjectAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(subjectAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(subjectAccount.accountId))
    }

    @Test
    fun recovery_branch3_add_validates() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Recovery relay: any member transports the account-key authorization (§8.2).
        val recovered = newDevice(h.crypto, h.account, "recovered")
        h.store(
            globalNode(
                crypto = h.crypto,
                author = h.oldPhone,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_000L),
                event = addDeviceKeyed(h.crypto, h.account, recovered),
            ),
        )
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(recovered.deviceId))
        assertContains(
            h.seen,
            IdentityStateChange.DeviceAdded(h.account.accountId, recovered.deviceId),
        )
    }

    @Test
    fun malformed_and_bad_signature_nodes_are_rejected() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.store(
            DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = RoomId.GLOBAL,
                senderAccountId = h.account.accountId,
                authorDeviceId = h.oldPhone.deviceId,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_000L),
                text = "not a control event",
            ),
        )
        val pc = newDevice(h.crypto, h.account, "pc")
        val wrongKey = h.crypto.generateSigningKeyPair()
        val badSig = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_100L),
            event = addDeviceBranch1(h.account, pc),
            signWith = wrongKey.privateKey.bytes,
        )
        h.store(badSig)
        runCurrent()

        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            if (row.payload is DagPayload.Text) {
                assertEquals(VerificationState.REJECTED, row.verificationState)
            }
        }
        assertEquals(VerificationState.REJECTED, h.verdictOf(badSig.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(pc.deviceId))
    }

    @Test
    fun fold_eventOfUnknownKind_isUnsupportedAndNotFolded() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val unknown = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_000L),
            event = GlobalEventPayload.Unknown(0x7F, byteArrayOf(0x7F, 1, 2)),
        )
        h.store(unknown)
        runCurrent()

        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(unknown.messageId))
    }

    @Test
    fun fold_globalEventWithUnknownBodyVersion_isUnsupported() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val template = globalNode(h.crypto, h.oldPhone, h.frontier(), epochSeconds(11_000L), addAccountEvent(h.account))

        val node = newerNode(h.crypto, h.oldPhone, template, inRoom = RoomId.GLOBAL)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(node.messageId))
    }

    @Test
    fun fold_nodeOfUnknownType_isUnsupported() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val template = globalNode(h.crypto, h.oldPhone, h.frontier(), epochSeconds(11_000L), addAccountEvent(h.account))

        val node = newerNode(h.crypto, h.oldPhone, template, inRoom = RoomId.GLOBAL, typeByte = 0x7F)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.UNSUPPORTED, h.verdictOf(node.messageId))
    }

    @Test
    fun fold_roomEventWithUnknownBodyVersionInGlobal_isRejected() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val template = DagPayload.RoomEvent(
            messageId = MessageId(Uuid.random()),
            roomId = RoomId(Uuid.random()),
            senderAccountId = h.account.accountId,
            authorDeviceId = h.oldPhone.deviceId,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_000L),
            eventBytes = byteArrayOf(1),
        )

        val node = newerNode(h.crypto, h.oldPhone, template, inRoom = RoomId.GLOBAL)
        h.store(node)
        runCurrent()

        assertIs<DagPayload.Opaque>(node)
        assertEquals(VerificationState.REJECTED, h.verdictOf(node.messageId))
    }

    @Test
    fun unknown_author_stays_pending_and_self_add_is_pending() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val strangerXKeys = h.crypto.generateSigningKeyPair()
        val strangerX = TestDevice(
            deviceId = h.crypto.peerIdFromPublicKey(strangerXKeys.publicKey),
            signingPublic = strangerXKeys.publicKey.bytes,
            signingPrivate = strangerXKeys.privateKey.bytes,
            encryptionPublic = h.crypto.generateEncryptionKeyPair().publicKey.bytes,
            account = h.account,
            torEndpoint = TorEndpoint("stranger-x.onion"),
        )
        val strangerZKeys = h.crypto.generateSigningKeyPair()
        val strangerZ = TestDevice(
            deviceId = h.crypto.peerIdFromPublicKey(strangerZKeys.publicKey),
            signingPublic = strangerZKeys.publicKey.bytes,
            signingPrivate = strangerZKeys.privateKey.bytes,
            encryptionPublic = h.crypto.generateEncryptionKeyPair().publicKey.bytes,
            account = h.account,
            torEndpoint = TorEndpoint("stranger-z.onion"),
        )
        val otherFresh = newDevice(h.crypto, h.account, "other-fresh")
        // Never-introduced author with no self-introduction link → PENDING, never REJECTED.
        val orphan = globalNode(
            crypto = h.crypto,
            author = strangerX,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_000L),
            event = addDeviceBranch1(h.account, otherFresh),
        )
        h.store(orphan)
        // A fresh device authoring its own add past genesis: the only self-introduction
        // key is the genesis one, so the author is unresolvable → PENDING (unverifiable,
        // not provably forged). Unilateral onboarding stays closed either way.
        val selfAdd = globalNode(
            crypto = h.crypto,
            author = strangerZ,
            prevIds = h.frontier(),
            createdAt = epochSeconds(11_100L),
            event = addDeviceBranch1(h.account, strangerZ),
        )
        h.store(selfAdd)
        runCurrent()

        assertEquals(VerificationState.PENDING, h.verdictOf(orphan.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(otherFresh.deviceId))
        assertEquals(VerificationState.PENDING, h.verdictOf(selfAdd.messageId))
        assertNull(h.identityRepo.getDeviceIdentity(strangerZ.deviceId))
    }

    @Test
    fun boot_on_empty_room_is_silent_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        runCurrent()

        assertTrue(h.seen.isEmpty())
        assertTrue(h.roomRepo.membersOfRoom(RoomId.GLOBAL).isEmpty())
    }


    @Test
    fun counter_ban_against_owner_device_kills_attacker_only() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (_, deviceB) = h.secondAdminAccount()
        runCurrent()

        // B (a grant-derived admin) bans the old phone (an OWNER device) at the
        // frontier: admins cannot remove the owner's devices, so the ban is ignored
        // whole — the owner's repair path survives.
        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))

        // Forged counter-ban by the still-active old phone: positioned after device B
        // exists (authorization-plausible) but forked off the root (concurrent with
        // the ignored ban — outside its ancestry, as every post-hoc forgery is).
        // No opposing pair forms (the ignored ban minted no seal): the owner's ban
        // stands alone and the attacker falls.
        val forged = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveDevice(deviceB.deviceId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
        assertTrue(h.seen.none {
            it is IdentityStateChange.DeviceRemoved && it.deviceId == h.oldPhone.deviceId
        })
    }

    @Test
    fun counter_ban_grant_derived_mutual_destruction() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        // The duel runs between two grant-derived admins (the owner is exempt from
        // mutual destruction, so neither side may hold the slot here).
        val (_, deviceB) = h.secondAdminAccount()
        runCurrent()
        val accountC = newAccount(h.crypto, "admin-c")
        val deviceC = newDevice(h.crypto, accountC, "device-c")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceC, accountC, bindingSig(h.crypto, accountC, deviceC)),
            grantAdmin = true,
        )
        runCurrent()

        // True order: B bans C's device at the frontier.
        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceC.deviceId)
        runCurrent()

        // Forged counter-ban: positioned after device B exists (so the forgery is
        // authorization-plausible and genuinely threatens the honest ban) but forked off
        // the root (concurrent with it — outside its ancestry, as every post-hoc forgery
        // is). Sorts before the honest ban, voids nothing.
        val forged = globalNode(
            crypto = h.crypto,
            author = deviceC,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveDevice(deviceB.deviceId),
        )
        h.store(forged)
        runCurrent()

        // Mutual destruction: the forgery is valid at its position (C still admin), and so
        // is the real ban (B's adminship is independent of the forgery) — both banned.
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceC.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceC.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
    }

    @Test
    fun sequential_duel_first_mover_wins() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (_, deviceB) = h.secondAdminAccount()
        runCurrent()

        // First mover: the old phone bans device B at the frontier.
        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceB.deviceId)
        runCurrent()

        // Retaliation chained off the frontier (sequential — the first ban is in its
        // ancestry): the author is tombstoned with no pair exemption → ignored.
        val retaliation = globalNode(
            crypto = h.crypto,
            author = deviceB,
            prevIds = h.frontier(),
            createdAt = epochSeconds(13_500L),
            event = GlobalEventPayload.RemoveDevice(h.oldPhone.deviceId),
        )
        h.store(retaliation)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceB.deviceId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation.messageId))
    }

    @Test
    fun non_admin_forged_ban_is_void() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val plainAccount = newAccount(h.crypto, "plain")
        val plainDevice = newDevice(h.crypto, plainAccount, "plain-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(plainDevice, plainAccount, bindingSig(h.crypto, plainAccount, plainDevice)),
            grantAdmin = false,
        )
        runCurrent()

        // No opposing ban exists, and the author is neither admin nor a sibling:
        // fails the rule on its own merits — forms no pair, drags nobody down.
        val forged = globalNode(
            crypto = h.crypto,
            author = plainDevice,
            prevIds = h.frontier(),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveDevice(h.oldPhone.deviceId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
    }

    @Test
    fun counter_demotion_backdated_forgery_demotes_both() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (accountB, deviceB) = h.secondAdminAccount()
        runCurrent()
        // Third admin C: the duel below runs between the two grant-derived admins
        // (the owner is irrevocable).
        val (accountC, deviceC) = h.secondAdminAccount()
        runCurrent()

        // True order: B demotes C at the frontier.
        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountC.accountId)
        runCurrent()
        assertFalse(h.identityRepo.isAccountAdmin(accountC.accountId))

        // Forged counter-demotion: positioned after account B exists (so the forgery is
        // authorization-plausible and genuinely threatens the honest demotion) but forked
        // off the root (concurrent with it — outside its ancestry, as every post-hoc
        // forgery is). Sorts before the honest demotion, voids nothing.
        val forged = globalNode(
            crypto = h.crypto,
            author = deviceC,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveAdmin(accountB.accountId),
        )
        h.store(forged)
        runCurrent()

        // Mutual destruction at the admin level: both demoted, both verdicts VERIFIED.
        assertFalse(h.identityRepo.isAccountAdmin(accountC.accountId))
        assertFalse(h.identityRepo.isAccountAdmin(accountB.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountB.accountId))
    }

    @Test
    fun ban_survives_backdated_self_serving_demotion() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (accountB, deviceB) = h.secondAdminAccount()
        runCurrent()
        // Third admin C: the banner (the owner is irrevocable, so the duel
        // runs between grant-derived admins).
        val (accountC, deviceC) = h.secondAdminAccount()
        runCurrent()

        // True order: C bans the rogue device at the frontier.
        h.become(deviceC, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceB.deviceId)
        runCurrent()

        // The rogue counter-demotes C, backdated to sort before the ban. A ban
        // target can't demote its way out: self-serving demotions don't disqualify
        // the banner, and the carried ban then voids the demotion — a single ban
        // suffices, no demote → ban → re-grant round-trip.
        val forged = globalNode(
            crypto = h.crypto,
            author = deviceB,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveAdmin(accountC.accountId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceB.deviceId))
        assertTrue(h.identityRepo.isAccountAdmin(accountC.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(deviceB.deviceId))
    }

    @Test
    fun demote_then_regrant_restores_admin() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (accountB, deviceB) = h.secondAdminAccount()
        runCurrent()

        val plainAccount = newAccount(h.crypto, "plain")
        val plainDevice = newDevice(h.crypto, plainAccount, "plain-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(12_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(plainDevice, plainAccount, bindingSig(h.crypto, plainAccount, plainDevice)),
            grantAdmin = false,
        )
        // Third admin C: demotes B (the owner is irrevocable, so the suite
        // exercises demotion on a grant-derived admin).
        val accountC = newAccount(h.crypto, "admin-c")
        val deviceC = newDevice(h.crypto, accountC, "device-c")
        h.tickTo(12_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceC, accountC, bindingSig(h.crypto, accountC, deviceC)),
            grantAdmin = true,
        )
        runCurrent()

        h.become(deviceC, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountB.accountId)
        runCurrent()
        assertFalse(h.identityRepo.isAccountAdmin(accountB.accountId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountB.accountId))

        // A surviving admin re-grants: a new interval opens, positional validity returns.
        h.tickTo(14_000L)
        h.projector.publishGrantAdmin(accountB.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(accountB.accountId))

        // Post-re-grant admin acts by B are valid again.
        h.become(deviceB, admin = true)
        h.tickTo(15_000L)
        h.projector.publishGrantAdmin(plainAccount.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(plainAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AdminGranted(plainAccount.accountId))
        assertTrue(h.identityRepo.isAccountAdmin(accountC.accountId))
    }

    @Test
    fun owner_demotion_and_removal_are_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (_, deviceB) = h.secondAdminAccount()
        runCurrent()

        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(h.account.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))

        h.tickTo(14_000L)
        h.projector.publishRemoveAccount(h.account.accountId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountAdmin(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identityRepo.getOwnerAccountId())
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun owner_handover_transfers_owner_and_removes_leaver() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        val (successorAccount, successorDevice) = h.sponsoredMember("successor")
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successorAccount.accountId)
        runCurrent()

        // Leaver tombstoned with all its devices; the successor is admin + owner
        // atomically — one event, no zero-owner window.
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getAccountStatus(h.account.accountId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(successorAccount.accountId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(successorDevice.deviceId))
        assertTrue(h.identityRepo.isAccountAdmin(successorAccount.accountId))
        assertTrue(h.identityRepo.isAccountOwner(successorAccount.accountId))
        assertFalse(h.identityRepo.isAccountOwner(h.account.accountId))
        assertEquals(successorAccount.accountId, h.identityRepo.getOwnerAccountId())
        assertContains(
            h.seen,
            IdentityStateChange.OwnerTransferred(h.account.accountId, successorAccount.accountId),
        )
        assertContains(h.seen, IdentityStateChange.AdminGranted(successorAccount.accountId))
        assertContains(h.seen, IdentityStateChange.AccountRemoved(h.account.accountId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(h.oldPhone.deviceId))
        assertEquals(listOf(successorAccount.accountId), h.roomRepo.membersOfRoom(RoomId.GLOBAL))
    }

    @Test
    fun owner_leave_without_successor_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId)
        runCurrent()

        // The owner slot is never empty: the leaver stays OWNER and ACTIVE.
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertEquals(h.account.accountId, h.identityRepo.getOwnerAccountId())
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertTrue(h.seen.none { it is IdentityStateChange.AccountRemoved })
    }

    @Test
    fun handover_with_unknown_successor_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, AccountId("ghost-account"))
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertEquals(
            VerificationState.VERIFIED,
            h.verdictOf(h.removeAccountNodes(h.account.accountId).single()),
        )
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_self_successor_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, h.account.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_device_less_successor_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // A device-less ACTIVE account: sponsored AddAccount with no paired AddDevice
        // (inert until a device lands — handing the slot to it would soft-lock the owner).
        val ghostAccount = newAccount(h.crypto, "ghost")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.store(
            globalNode(
                crypto = h.crypto,
                author = h.oldPhone,
                prevIds = h.frontier(),
                createdAt = epochSeconds(11_000L),
                event = addAccountEvent(ghostAccount),
            ),
        )
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(ghostAccount.accountId))

        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, ghostAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertFalse(h.identityRepo.isAccountOwner(ghostAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun handover_with_relay_only_successor_is_noop() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        // An account whose only device is a headless relay cannot author room content: not a valid owner.
        val (relayAccount, _) = h.sponsoredMember("relay", DeviceType.HEADLESS)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(relayAccount.accountId))

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, relayAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(h.account.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertFalse(h.identityRepo.isAccountOwner(relayAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun non_owner_remove_with_successor_is_ignored_whole() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        val (plainAccount, _) = h.sponsoredMember("plain")
        val (successorAccount, _) = h.sponsoredMember("successor")
        runCurrent()
        val (accountB, deviceB) = h.secondAdminAccount()
        runCurrent()

        // B is admin, so the removal alone would be valid — the smuggled successor
        // field poisons it whole instead.
        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(plainAccount.accountId, successorAccount.accountId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(plainAccount.accountId))
        assertFalse(h.identityRepo.isAccountOwner(successorAccount.accountId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
        assertTrue(h.seen.none { it is IdentityStateChange.AccountRemoved })
    }

    @Test
    fun admin_remove_device_of_owner_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (_, deviceB) = h.secondAdminAccount()
        runCurrent()

        h.become(deviceB, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertTrue(h.seen.none {
            it is IdentityStateChange.DeviceRemoved && it.deviceId == h.oldPhone.deviceId
        })
    }

    @Test
    fun competing_handovers_first_wins() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        val (successor1, _) = h.sponsoredMember("successor-1")
        val (successor2, _) = h.sponsoredMember("successor-2")
        runCurrent()

        // First handover lands; the second is authored by a now-removed account off a
        // stale frontier — the leaver is already tombstoned at its position, so the
        // duplicate is ignored (first in canonical order wins).
        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successor1.accountId)
        runCurrent()
        h.tickTo(14_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successor2.accountId)
        runCurrent()

        assertTrue(h.identityRepo.isAccountOwner(successor1.accountId))
        assertFalse(h.identityRepo.isAccountOwner(successor2.accountId))
        assertEquals(successor1.accountId, h.identityRepo.getOwnerAccountId())
        assertEquals(
            listOf(
                IdentityStateChange.OwnerTransferred(h.account.accountId, successor1.accountId),
            ),
            h.seen.filterIsInstance<IdentityStateChange.OwnerTransferred>(),
        )
    }

    @Test
    fun backdated_handover_by_banned_owner_device_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        val (successorAccount, _) = h.sponsoredMember("successor")
        runCurrent()

        // The owner device removes itself (own-account path — honored).
        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))

        // A backdated handover by the banned device, forked off the root (outside the
        // ban's ancestry, as every post-hoc forgery is) — the author cut voids it.
        val forged = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_000L),
            event = GlobalEventPayload.RemoveAccount(h.account.accountId, successorAccount.accountId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertTrue(h.identityRepo.isAccountOwner(h.account.accountId))
        assertFalse(h.identityRepo.isAccountOwner(successorAccount.accountId))
        assertTrue(h.seen.none { it is IdentityStateChange.OwnerTransferred })
    }

    @Test
    fun backdated_handover_by_banned_successor_device_is_ignored() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Legitimate handover first: genesis A hands over to successor S.
        h.tickTo(11_000L)
        val (successorAccount, successorDevice) = h.sponsoredMember("successor")
        // A second member T, for the forged handover to name (positionally valid).
        h.tickTo(11_500L)
        val (targetAccount, _) = h.sponsoredMember("target")
        runCurrent()
        h.become(h.oldPhone, admin = true)
        h.tickTo(12_000L)
        h.projector.publishRemoveAccount(h.account.accountId, successorAccount.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountOwner(successorAccount.accountId))

        // S discards its own device (own-account path — honored, seals).
        h.become(successorDevice, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(successorDevice.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(successorDevice.deviceId))

        // A backdated handover by the banned successor device, forked off the root
        // (outside the ban's ancestry, as every post-hoc forgery is). The carried
        // tombstone must not kill the successor's own intro mid-loop — rule 2 governs
        // re-entry, not the historical intro of an already-banned device — or the ban
        // could never re-mint and the oscillation would keep the forged handover.
        val forged = globalNode(
            crypto = h.crypto,
            author = successorDevice,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_500L),
            event = GlobalEventPayload.RemoveAccount(successorAccount.accountId, targetAccount.accountId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getAccountStatus(successorAccount.accountId))
        assertTrue(h.identityRepo.isAccountOwner(successorAccount.accountId))
        assertEquals(successorAccount.accountId, h.identityRepo.getOwnerAccountId())
        assertFalse(h.identityRepo.isAccountOwner(targetAccount.accountId))
        assertEquals(
            listOf(IdentityStateChange.OwnerTransferred(h.account.accountId, successorAccount.accountId)),
            h.seen.filterIsInstance<IdentityStateChange.OwnerTransferred>(),
        )
    }

    @Test
    fun backdated_grant_by_demoted_admin_is_void() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val (accountB, deviceB) = h.secondAdminAccount()
        runCurrent()

        val plainAccount = newAccount(h.crypto, "plain")
        val plainDevice = newDevice(h.crypto, plainAccount, "plain-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(12_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(plainDevice, plainAccount, bindingSig(h.crypto, plainAccount, plainDevice)),
            grantAdmin = false,
        )
        // Third admin C so the demotion below targets a grant-derived admin
        // (the owner is irrevocable).
        val accountC = newAccount(h.crypto, "admin-c2")
        val deviceC = newDevice(h.crypto, accountC, "device-c2")
        h.tickTo(12_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceC, accountC, bindingSig(h.crypto, accountC, deviceC)),
            grantAdmin = true,
        )
        runCurrent()

        // C demotes B at the frontier…
        h.become(deviceC, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveAdmin(accountB.accountId)
        runCurrent()
        assertFalse(h.identityRepo.isAccountAdmin(accountB.accountId))

        // …then B forges a grant positioned before the demotion (but after B's own
        // add, so the forgery is authorization-plausible): outside the demotion's
        // seal (the demoter never vouched for it) → ignored, stored VERIFIED.
        val forged = globalNode(
            crypto = h.crypto,
            author = deviceB,
            prevIds = listOf(h.rootId()),
            createdAt = epochSeconds(12_600L),
            event = GlobalEventPayload.GrantAdmin(plainAccount.accountId),
        )
        h.store(forged)
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertFalse(h.identityRepo.isAccountAdmin(plainAccount.accountId))
    }

    @Test
    fun owner_device_ban_ignored_own_retaliation_stands() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Sibling device G on the genesis account.
        val siblingG = newDevice(h.crypto, h.account, "sibling-g")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(siblingG))
        runCurrent()

        // Account X sponsored, then granted admin by G.
        val accountX = newAccount(h.crypto, "x")
        val deviceX = newDevice(h.crypto, accountX, "device-x")
        h.tickTo(11_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceX, accountX, bindingSig(h.crypto, accountX, deviceX)),
            grantAdmin = false,
        )
        h.become(siblingG, admin = true)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(accountX.accountId))

        // X bans the old phone (an OWNER device) at the frontier: ignored whole —
        // admins cannot remove the owner's devices.
        h.become(deviceX, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        val banXId = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { row ->
                val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
                event is GlobalEventPayload.RemoveDevice && event.targetDeviceId == h.oldPhone.deviceId
            }.payload.messageId
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))

        // The old phone removes its sibling G (own-account path, unaffected by the
        // ignored ban): the owner's housekeeping still works. Honest-shaped removal
        // off the full frontier — everything the remover synced stays inside the
        // (trivially single-revocation) seal, so third-party adminship is untouched.
        val retaliation = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = h.frontier(),
            createdAt = epochSeconds(13_500L),
            event = GlobalEventPayload.RemoveDevice(siblingG.deviceId),
        )
        h.store(retaliation)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(siblingG.deviceId))
        assertTrue(h.identityRepo.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation.messageId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(banXId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(siblingG.deviceId))
    }

    @Test
    fun owner_narrow_removal_seals_outside_grant() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Sibling device G on the genesis account.
        val siblingG = newDevice(h.crypto, h.account, "sibling-g")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(siblingG))
        runCurrent()

        // Account X sponsored, then granted admin by G.
        val accountX = newAccount(h.crypto, "x")
        val deviceX = newDevice(h.crypto, accountX, "device-x")
        h.tickTo(11_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceX, accountX, bindingSig(h.crypto, accountX, deviceX)),
            grantAdmin = false,
        )
        h.become(siblingG, admin = true)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(accountX.accountId))

        // X bans the old phone (an OWNER device) at the frontier: ignored whole.
        h.become(deviceX, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(h.oldPhone.deviceId)
        runCurrent()
        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))

        // Forgery-shaped removal of G off a stale fork: the grant sits outside the
        // ban's ancestry, so the seal voids it — the standard seal collateral (§3),
        // recoverable by re-grant. The owner exemption covers being targeted, not
        // the collateral of owner-authored narrow bans: a single revocation folds
        // stably with no oscillation to resurrect the grant.
        val gAddId = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { row ->
                val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
                event is GlobalEventPayload.AddDevice && event.deviceId == siblingG.deviceId
            }.payload.messageId
        val retaliation = globalNode(
            crypto = h.crypto,
            author = h.oldPhone,
            prevIds = listOf(gAddId),
            createdAt = epochSeconds(12_500L),
            event = GlobalEventPayload.RemoveDevice(siblingG.deviceId),
        )
        h.store(retaliation)
        runCurrent()

        assertEquals(IdentityStatus.ACTIVE, h.identityRepo.getDeviceStatus(h.oldPhone.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(siblingG.deviceId))
        assertFalse(h.identityRepo.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(retaliation.messageId))
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(siblingG.deviceId))
        assertContains(h.seen, IdentityStateChange.AdminRevoked(accountX.accountId))
    }

    @Test
    fun granter_ban_cycle_resolves_against_attacker() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // The 6.2 cycle runs between grant-derived accounts only (no owner principal
        // may appear: owner devices are unbannable and would dissolve the cycle).
        // Granter G grants the banner X; the attacker A is a third admin.
        val accountG = newAccount(h.crypto, "granter")
        val deviceG = newDevice(h.crypto, accountG, "granter-device")
        h.become(h.oldPhone, admin = true)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceG, accountG, bindingSig(h.crypto, accountG, deviceG)),
            grantAdmin = true,
        )
        runCurrent()

        val accountX = newAccount(h.crypto, "x")
        val deviceX = newDevice(h.crypto, accountX, "device-x")
        h.tickTo(11_500L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceX, accountX, bindingSig(h.crypto, accountX, deviceX)),
            grantAdmin = false,
        )
        val accountA = newAccount(h.crypto, "attacker")
        val deviceA = newDevice(h.crypto, accountA, "attacker-device")
        h.tickTo(11_600L)
        h.projector.publishSponsoredNewAccount(
            inviteFor(deviceA, accountA, bindingSig(h.crypto, accountA, deviceA)),
            grantAdmin = true,
        )
        h.become(deviceG, admin = true)
        h.tickTo(12_000L)
        h.projector.publishGrantAdmin(accountX.accountId)
        runCurrent()
        assertTrue(h.identityRepo.isAccountAdmin(accountX.accountId))

        // True order: X bans the attacker at the frontier.
        h.become(deviceX, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(deviceA.deviceId)
        val banXId = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { row ->
                val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
                event is GlobalEventPayload.RemoveDevice && event.targetDeviceId == deviceA.deviceId
            }.payload.messageId
        runCurrent()

        // Retaliation: the attacker bans its granter G — positionally valid (G's grant
        // synced long before), but forked off a stale frontier that excludes G's grant,
        // so the grant is outside the ban's ancestry. Two self-consistent fixpoints;
        // the oscillation tie-break keeps the maximal-revocation one.
        val gAddId = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .first { row ->
                val event = (row.payload as? DagPayload.GlobalEvent)?.decodeEvent()
                event is GlobalEventPayload.AddDevice && event.deviceId == deviceG.deviceId
            }.payload.messageId
        val forged = globalNode(
            crypto = h.crypto,
            author = deviceA,
            prevIds = listOf(gAddId),
            createdAt = epochSeconds(12_500L),
            event = GlobalEventPayload.RemoveDevice(deviceG.deviceId),
        )
        h.store(forged)
        runCurrent()

        // The attacker is banned (its own revocation stands); the banner's adminship is
        // intact. Collateral, per the contested-principal-loses doctrine: the validly-
        // positioned retaliation takes the innocent granter G down with the attacker —
        // griefing-only, auditable, recoverable by re-adding G with a fresh device id.
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceA.deviceId))
        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(deviceG.deviceId))
        assertTrue(h.identityRepo.isAccountAdmin(accountX.accountId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(forged.messageId))
        assertEquals(VerificationState.VERIFIED, h.verdictOf(banXId))
    }

    // ------------------------------------------------------------------
    // Fuzz property tests (§9): seeded adversarial graphs over the same Harness.
    // The retaliation invariant under test: post-revocation forgeries by the revoked
    // principal change nothing — the revoked stay revoked, nobody else moves.
    // ------------------------------------------------------------------

    private data class FuzzSnapshot(
        val roleStatuses: Map<String, String?>,
        val verdicts: Map<MessageId, VerificationState>,
        val seenSize: Int,
    )

    private class FuzzRoles(
        val harness: Harness,
        val genesisAccount: TestAccount,
        val victim: TestDevice,
        val banner: TestDevice,
        val sibling: TestDevice,
        val extraAccount: TestAccount?,
        val extraDevice: TestDevice?,
        val forgedDeviceIds: List<PeerId> = emptyList(),
    )

    private suspend fun snapshotOf(h: Harness, r: FuzzRoles): FuzzSnapshot {
        val roles = LinkedHashMap<String, String?>()
        roles["victim"] = h.identityRepo.getDeviceStatus(r.victim.deviceId)?.name
        roles["banner"] = h.identityRepo.getDeviceStatus(r.banner.deviceId)?.name
        roles["sibling"] = h.identityRepo.getDeviceStatus(r.sibling.deviceId)?.name
        roles["extra"] = r.extraDevice?.let { h.identityRepo.getDeviceStatus(it.deviceId)?.name }
        roles["genesisAdmin"] = h.identityRepo.isAccountAdmin(r.genesisAccount.accountId).toString()
        roles["genesisOwner"] = h.identityRepo.isAccountOwner(r.genesisAccount.accountId).toString()
        roles["extraAdmin"] =
            r.extraAccount?.let { h.identityRepo.isAccountAdmin(it.accountId).toString() }
        val verdicts = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
            .associate { it.payload.messageId to it.verificationState }
        return FuzzSnapshot(roles, verdicts, h.seen.size)
    }

    /** Builds one fuzz world: honest prefix (identical for a given seed), then optional
     *  forgeries. The honest ban always lands at 14_000; forgeries declare earlier
     *  positions off stale frontiers. */
    private suspend fun TestScope.buildFuzzRoles(
        seed: Int,
        withForgeries: Boolean,
        counterBan: Boolean,
    ): FuzzRoles {
        val random = Random(seed)
        val crypto = DefaultCryptoProvider()
        val a0 = newAccount(crypto, "a0")
        val d0 = newDevice(crypto, a0, "d0")
        val h = Harness(crypto, a0, d0)
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        // Sibling always present: keeps banner/victim selection total.
        val d1 = newDevice(crypto, a0, "d1")
        h.tickTo(11_000L)
        h.projector.publishOwnAccountDevice(inviteFor(d1))
        runCurrent()

        // Optional sponsored account, optionally admin.
        var a1: TestAccount? = null
        var e0: TestDevice? = null
        var a1Admin = false
        if (random.nextBoolean()) {
            a1 = newAccount(crypto, "a1")
            e0 = newDevice(crypto, a1, "e0")
            a1Admin = random.nextBoolean()
            h.become(d0, admin = true)
            h.tickTo(11_500L)
            h.projector.publishSponsoredNewAccount(
                inviteFor(e0, a1, bindingSig(crypto, a1, e0)),
                grantAdmin = a1Admin,
            )
            runCurrent()
        }

        // Banner: the other genesis device — same account as the victim, so the honest
        // ban always lands via the own-account path. A cross-account admin cannot ban
        // an owner-account device (the ban would be ignored, the "banned" victim would
        // stay ACTIVE, and the retaliation invariant under test would be void) — the
        // optional a1 admin still feeds forgery variety below.
        val victim = if (random.nextBoolean()) d0 else d1
        val banner = if (victim.deviceId == d0.deviceId) d1 else d0
        h.become(banner, admin = true)
        h.tickTo(14_000L)
        h.projector.publishRemoveDevice(victim.deviceId)
        runCurrent()

        // Forged placement is pinned, not random: every forgery branches off the root
        // with a fixed per-index timestamp that avoids all honest ticks
        // (10_000/11_000/11_500/14_000). Random stale subsets and random timestamps were
        // tried here and produced run-varying canonical positions with no change in the
        // security-relevant shapes (backdated + concurrent + outside the ban's ancestry
        // hold in all cases) — pinning keeps the suite deterministic while preserving
        // them. (Multi-level forged chains and sequential-position forgeries are covered
        // by the deterministic backdated_add_cascade and sequential_duel tests.)
        val forgedIds = mutableListOf<PeerId>()
        if (withForgeries && !counterBan) {
            val root = h.rootId()
            val slots = longArrayOf(10_500L, 11_250L, 12_500L, 13_500L)
            repeat(1 + random.nextInt(4)) { i ->
                val at = epochSeconds(slots[i])
                when (random.nextInt(4)) {
                    // Backdated branch-1 add by the banned victim.
                    0 -> {
                        val fresh = newDevice(crypto, a0, "fuzz-$seed-$i")
                        forgedIds.add(fresh.deviceId)
                        h.store(
                            globalNode(
                                crypto, victim,
                                prevIds = listOf(root),
                                createdAt = at,
                                event = addDeviceBranch1(a0, fresh),
                            ),
                        )
                    }
                    // Backdated grant by the victim's (still admin) account.
                    1 -> {
                        val target =
                            if (a1 != null && random.nextBoolean()) a1 else a0
                        h.store(
                            globalNode(
                                crypto, victim,
                                prevIds = listOf(root),
                                createdAt = at,
                                event = GlobalEventPayload.GrantAdmin(target.accountId),
                            ),
                        )
                    }
                    // Duplicate re-add of the victim (tombstone stands).
                    2 -> {
                        val author = if (random.nextBoolean()) victim else banner
                        h.store(
                            globalNode(
                                crypto, author,
                                prevIds = listOf(root),
                                createdAt = at,
                                event = addDeviceBranch1(a0, victim),
                            ),
                        )
                    }
                    // Banned-author removal of an uninvolved third device: void, and
                    // (unlike a counter-ban of the banner, which forms a genuine opposing
                    // pair) it threatens no honest chain, so the loop converges without
                    // oscillation. The banner itself is excluded as a target here —
                    // counter-bans have dedicated tests.
                    else -> {
                        val pool = (listOf(d0, d1) + listOfNotNull(e0)).filter {
                            it.deviceId != victim.deviceId && it.deviceId != banner.deviceId
                        }
                        if (pool.isEmpty()) {
                            h.store(
                                globalNode(
                                    crypto, banner,
                                    prevIds = listOf(root),
                                    createdAt = at,
                                    event = addDeviceBranch1(a0, victim),
                                ),
                            )
                        } else {
                            h.store(
                                globalNode(
                                    crypto, victim,
                                    prevIds = listOf(root),
                                    createdAt = at,
                                    event = GlobalEventPayload.RemoveDevice(pool.random(random).deviceId),
                                ),
                            )
                        }
                    }
                }
                runCurrent()
            }
        }
        if (withForgeries && counterBan) {
            // Plausible counter-ban: positioned after the banner exists (its target must
            // exist at the forged position), concurrent ancestry (stale fork).
            h.store(
                globalNode(
                    crypto, victim,
                    prevIds = listOf(h.rootId()),
                    createdAt = epochSeconds(13_500L),
                    event = GlobalEventPayload.RemoveDevice(banner.deviceId),
                ),
            )
            runCurrent()
        }
        return FuzzRoles(h, a0, victim, banner, d1, a1, e0, forgedIds)
    }

    @Test
    fun fuzz_post_ban_forgeries_change_nothing() = runTest {
        repeat(25) { seed ->
            // Same honest prefix twice (identical randomness); forgeries only in run B.
            // Role outcomes must match exactly; forged devices must never materialize.
            val honest = buildFuzzRoles(seed, withForgeries = false, counterBan = false)
            val attacked = buildFuzzRoles(seed, withForgeries = true, counterBan = false)
            runCurrent()

            assertEquals(
                snapshotOf(honest.harness, honest).roleStatuses,
                snapshotOf(attacked.harness, attacked).roleStatuses,
                "seed $seed",
            )
            for (id in attacked.forgedDeviceIds) {
                assertNull(attacked.harness.identityRepo.getDeviceIdentity(id), "seed $seed")
            }
            // Refold stability on the attacked world: re-triggering a fold over the
            // identical stored set changes no verdict, no status, no emission.
            val before = snapshotOf(attacked.harness, attacked)
            attacked.harness.store(
                attacked.harness.messageRepo.findAllInRoom(RoomId.GLOBAL).first().payload,
            )
            runCurrent()
            assertEquals(before, snapshotOf(attacked.harness, attacked), "seed $seed")
        }
    }

    @Test
    fun fuzz_counter_ban_never_rescues_attacker() = runTest {
        repeat(25) { seed ->
            val world = buildFuzzRoles(seed, withForgeries = true, counterBan = true)
            val h = world.harness
            // Mutual destruction or lone honest ban — but the attacker is banned in every
            // fixpoint, and refolds are stable.
            assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(world.victim.deviceId))
            assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(world.banner.deviceId))
            val before = snapshotOf(h, world)
            h.store(h.messageRepo.findAllInRoom(RoomId.GLOBAL).first().payload)
            runCurrent()
            assertEquals(before, snapshotOf(h, world), "seed $seed")
        }
    }

    @Test
    fun fuzz_counter_demotion_demotes_both() = runTest {
        repeat(25) { seed ->
            val crypto = DefaultCryptoProvider()
            val a0 = newAccount(crypto, "a0")
            val d0 = newDevice(crypto, a0, "d0")
            val h = Harness(crypto, a0, d0)
            h.startIn(backgroundScope)
            h.genesis()
            runCurrent()

            // Two grant-derived admin accounts; demoter demotes the other; forged
            // counter-demotion, positioned after the target account exists, concurrent
            // ancestry. (The owner is irrevocable, so the duel avoids it.)
            val a1 = newAccount(crypto, "a1")
            val e0 = newDevice(crypto, a1, "e0")
            h.become(d0, admin = true)
            h.tickTo(11_000L)
            h.projector.publishSponsoredNewAccount(
                inviteFor(e0, a1, bindingSig(crypto, a1, e0)),
                grantAdmin = true,
            )
            runCurrent()
            val a2 = newAccount(crypto, "a2")
            val e1 = newDevice(crypto, a2, "e1")
            h.tickTo(11_500L)
            h.projector.publishSponsoredNewAccount(
                inviteFor(e1, a2, bindingSig(crypto, a2, e1)),
                grantAdmin = true,
            )
            runCurrent()
            h.become(e0, admin = true)
            h.tickTo(14_000L)
            h.projector.publishRemoveAdmin(a2.accountId)
            runCurrent()
            h.store(
                globalNode(
                    crypto, e1,
                    prevIds = listOf(h.rootId()),
                    createdAt = epochSeconds(13_500L),
                    event = GlobalEventPayload.RemoveAdmin(a1.accountId),
                ),
            )
            runCurrent()

            assertFalse(h.identityRepo.isAccountAdmin(a2.accountId), "seed $seed")
            assertFalse(h.identityRepo.isAccountAdmin(a1.accountId), "seed $seed")
            val seenSize = h.seen.size
            val verdictsBefore = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
                .associate { it.payload.messageId to it.verificationState }
            h.store(h.messageRepo.findAllInRoom(RoomId.GLOBAL).first().payload)
            runCurrent()
            val verdictsAfter = h.messageRepo.findAllInRoom(RoomId.GLOBAL)
                .associate { it.payload.messageId to it.verificationState }
            assertEquals(verdictsBefore, verdictsAfter, "seed $seed")
            assertEquals(seenSize, h.seen.size, "seed $seed")
        }
    }

    private suspend fun rotatedSpkFor(crypto: CryptoProvider, device: TestDevice): SignedPreKey {
        val pair = crypto.generateEncryptionKeyPair()
        return SignedPreKey(
            id = crypto.signedPreKeyIdFromPublicKey(pair.publicKey),
            deviceId = device.deviceId,
            publicKey = pair.publicKey,
            signature = crypto.signDetached(SigningPrivateKey(device.signingPrivate), pair.publicKey.bytes),
        )
    }

    @Test
    fun set_signed_prekey_peer_rotation_replaces_stored_spk() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        val initial = spkFor(h.crypto, newcomer)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteWithSpk(newcomer, newcomerAccount, initial, bindingSig(h.crypto, newcomerAccount, newcomer)),
            grantAdmin = false,
        )
        runCurrent()
        assertEquals(initial.id, h.identityRepo.getActiveSignedPreKeyForDevice(newcomer.deviceId)?.id)

        val rotated = rotatedSpkFor(h.crypto, newcomer)
        h.become(newcomer, admin = false)
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        val active = assertNotNull(h.identityRepo.getActiveSignedPreKeyForDevice(newcomer.deviceId))
        assertEquals(rotated.id, active.id)
        assertEquals(rotated.publicKey, active.publicKey)
        assertEquals(listOf(rotated.id), h.identityRepo.getSignedPreKeyIds(newcomer.deviceId))
        assertEquals(rotated.id, h.identityRepo.getDeviceIdentity(newcomer.deviceId)?.signedPreKey?.id)
    }

    @Test
    fun set_signed_prekey_with_bad_signature_keeps_current_spk() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val newcomerAccount = newAccount(h.crypto, "newcomer")
        val newcomer = newDevice(h.crypto, newcomerAccount, "newcomer-device")
        val initial = spkFor(h.crypto, newcomer)
        h.tickTo(11_000L)
        h.projector.publishSponsoredNewAccount(
            inviteWithSpk(newcomer, newcomerAccount, initial, bindingSig(h.crypto, newcomerAccount, newcomer)),
            grantAdmin = false,
        )
        runCurrent()

        val genuine = rotatedSpkFor(h.crypto, newcomer)
        val forged = SignedPreKey(
            id = genuine.id,
            deviceId = genuine.deviceId,
            publicKey = genuine.publicKey,
            signature = genuine.signature.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() },
        )
        h.become(newcomer, admin = false)
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(forged)
        runCurrent()

        assertEquals(initial.id, h.identityRepo.getActiveSignedPreKeyForDevice(newcomer.deviceId)?.id)
    }

    @Test
    fun set_signed_prekey_local_rotation_retires_old_and_activates_pending() = runTest {
        val h = newHarness()
        val initial = spkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertLocalAccount(toAccountRecord(h.account), AccountRole.OWNER, provisional = false)
        h.identityRepo.insertLocalDevice(
            h.account.accountId,
            toDeviceRecord(h.oldPhone).copy(signedPreKey = initial),
            provisional = false,
        )
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val rotated = rotatedSpkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertPendingSignedPreKey(rotated, epochSeconds(10_500L))
        h.tickTo(11_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        val byId = h.identityRepo.getLocalSignedPreKeys().associateBy { it.preKey.id }
        assertEquals(SignedPreKeyStatus.RETIRED, byId.getValue(initial.id).status)
        assertEquals(SignedPreKeyStatus.ACTIVE, byId.getValue(rotated.id).status)
        assertEquals(rotated.id, h.identityRepo.getActiveSignedPreKeyForDevice(h.oldPhone.deviceId)?.id)
    }

    private fun avatarRef(): MediaRef = MediaRef(FileId("c".repeat(64)), "image/png", 100L, null)

    @Test
    fun commit_metadataNode_writesNameEntriesAndMedia() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.publishMetadata(
            entries = listOf(MetadataEntry("name", "Ada L."), MetadataEntry("bio", "hello")),
            media = listOf(MediaEntry("avatar", avatarRef())),
        )
        runCurrent()

        val subject = MetadataSubject.Account(h.account.accountId)
        assertEquals("Ada L.", h.identityRepo.getAccountIdentity(h.account.accountId)?.displayName)
        assertEquals(listOf(MetadataEntry("bio", "hello")), h.metadata.entriesOf(subject, RoomId.GLOBAL))
        assertEquals(
            listOf(StoredMediaRef(subject, RoomId.GLOBAL, "avatar", avatarRef())),
            h.metadata.mediaOf(subject, RoomId.GLOBAL),
        )
    }

    @Test
    fun commit_metadataOverBudget_dropsWholeEntries() = runTest {
        val h = newHarness()
        h.config.value = OrchestratorConfig(metadataBudgetBytes = 16)
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.publishMetadata(
            listOf(
                MetadataEntry("name", "Ada"),
                MetadataEntry("a", "x".repeat(40)),
                MetadataEntry("b", "short"),
            ),
        )
        runCurrent()

        assertEquals(
            listOf(MetadataEntry("b", "short")),
            h.metadata.entriesOf(MetadataSubject.Account(h.account.accountId), RoomId.GLOBAL),
        )
    }

    @Test
    fun commit_noMetadataNode_keepsAddAccountNameAndNoRows() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val subject = MetadataSubject.Account(h.account.accountId)
        assertEquals(h.account.displayName, h.identityRepo.getAccountIdentity(h.account.accountId)?.displayName)
        assertTrue(h.metadata.entriesOf(subject, RoomId.GLOBAL).isEmpty())
        assertTrue(h.metadata.mediaOf(subject, RoomId.GLOBAL).isEmpty())
        assertTrue(h.seen.none { it is IdentityStateChange.AccountMetadataChanged })
    }

    @Test
    fun commit_metadataNodeChange_emitsAccountMetadataChangedOncePerChange() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.publishMetadata(listOf(MetadataEntry("name", "One")))
        runCurrent()
        h.publishMetadata(listOf(MetadataEntry("name", "Two")), at = 12_000L)
        runCurrent()

        assertEquals(
            listOf(
                IdentityStateChange.AccountMetadataChanged(h.account.accountId),
                IdentityStateChange.AccountMetadataChanged(h.account.accountId),
            ),
            h.seen.filterIsInstance<IdentityStateChange.AccountMetadataChanged>(),
        )
    }

    @Test
    fun commit_nothingMetadataRelatedChanged_doesNotReplaceRows() = runTest {
        val h = newHarness()
        val initial = spkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertLocalAccount(toAccountRecord(h.account), AccountRole.OWNER, provisional = false)
        h.identityRepo.insertLocalDevice(
            h.account.accountId,
            toDeviceRecord(h.oldPhone).copy(signedPreKey = initial),
            provisional = false,
        )
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.publishMetadata(listOf(MetadataEntry("name", "One")))
        runCurrent()
        val replacesBefore = h.metadata.replaceCount

        val rotated = rotatedSpkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertPendingSignedPreKey(rotated, epochSeconds(11_500L))
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        assertEquals(replacesBefore, h.metadata.replaceCount)
    }

    @Test
    fun commit_budgetChange_rewritesRowsAndEmitsMetadataChanged() = runTest {
        val h = newHarness()
        val initial = spkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertLocalAccount(toAccountRecord(h.account), AccountRole.OWNER, provisional = false)
        h.identityRepo.insertLocalDevice(
            h.account.accountId,
            toDeviceRecord(h.oldPhone).copy(signedPreKey = initial),
            provisional = false,
        )
        h.config.value = OrchestratorConfig(metadataBudgetBytes = 16)
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.publishMetadata(listOf(MetadataEntry("name", "Ada"), MetadataEntry("a", "x".repeat(40))))
        runCurrent()
        val subject = MetadataSubject.Account(h.account.accountId)
        assertTrue(h.metadata.entriesOf(subject, RoomId.GLOBAL).isEmpty())
        h.seen.clear()

        h.config.value = OrchestratorConfig(metadataBudgetBytes = 100)
        val rotated = rotatedSpkFor(h.crypto, h.oldPhone)
        h.identityRepo.insertPendingSignedPreKey(rotated, epochSeconds(11_500L))
        h.tickTo(12_000L)
        h.projector.publishSetSignedPreKey(rotated)
        runCurrent()

        assertEquals(listOf(MetadataEntry("a", "x".repeat(40))), h.metadata.entriesOf(subject, RoomId.GLOBAL))
        assertEquals(
            listOf(IdentityStateChange.AccountMetadataChanged(h.account.accountId)),
            h.seen.filterIsInstance<IdentityStateChange.AccountMetadataChanged>(),
        )
    }

    @Test
    fun commit_bootBaseline_staysSilentOnStoredMetadata() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.publishMetadata(listOf(MetadataEntry("name", "One")))
        runCurrent()

        val rebooted = Harness(h.crypto, h.account, h.oldPhone)
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            rebooted.messageRepo.insert(row.payload, row.isOrphaned, row.ancestryComplete, VerificationState.PENDING)
        }
        rebooted.startIn(backgroundScope)
        runCurrent()

        assertEquals("One", rebooted.identityRepo.getAccountIdentity(h.account.accountId)?.displayName)
        assertTrue(rebooted.seen.none { it is IdentityStateChange.AccountMetadataChanged })
    }

    @Test
    fun publishUpdateAccountMetadata_pushesHotMediaToOtherActiveMembers() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val other = AccountId("other-member")
        h.roomRepo.upsertMember(RoomId.GLOBAL, other, org.yapyap.protocol.RoomMemberRole.MEMBER)

        h.publishMetadata(
            entries = listOf(MetadataEntry("name", "Ada")),
            media = listOf(MediaEntry("avatar", avatarRef())),
        )
        runCurrent()

        assertEquals(listOf(avatarRef().fileId to other), h.attachments.pushes)
        assertEquals(
            1,
            h.messageRepo.findAllInRoom(RoomId.GLOBAL).count {
                (it.payload as? DagPayload.GlobalEvent)?.decodeEvent() is GlobalEventPayload.UpdateAccountMetadata
            },
        )
    }

    private fun pushGateway(projectId: String = "yapyap-push"): DeviceService.PushGateway =
        DeviceService.PushGateway(FcmClientConfig(projectId, "1:2:android:3", "api-key", "2"))

    /** An entry from a newer writer: kind 2 is reserved for ICE servers, which this version does not read. */
    private fun unknownEntry(): DeviceService = DeviceService.Unknown(77, byteArrayOf(7, 7))

    /** Stores [event] in [h] as a node the genesis device authored elsewhere, as ingest would. */
    private suspend fun storeFromGenesisDevice(h: Harness, event: GlobalEventPayload, at: Long): MessageId {
        val node = globalNode(h.crypto, h.oldPhone, h.frontier(), epochSeconds(at), event)
        h.store(node)
        return node.messageId
    }

    @Test
    fun publishSetDeviceServices_gateway_commitsItAndEmitsDeviceServicesChanged() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        val device = h.oldPhone.deviceId
        assertEquals(mapOf(device to listOf<DeviceService>(pushGateway())), h.identityRepo.getActiveDeviceServices())
        assertEquals(
            listOf(IdentityStateChange.DeviceServicesChanged(device)),
            h.seen.filterIsInstance<IdentityStateChange.DeviceServicesChanged>(),
        )
    }

    @Test
    fun publishSetDeviceServices_emptyListAfterAGateway_withdrawsIt() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        h.tickTo(12_000L)
        h.projector.publishSetDeviceServices(emptyList())
        runCurrent()

        assertTrue(h.identityRepo.getActiveDeviceServices().isEmpty())
        assertEquals(2, h.seen.count { it is IdentityStateChange.DeviceServicesChanged })
    }

    @Test
    fun commit_unknownServiceKindBesideAGateway_commitsBoth() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val node = storeFromGenesisDevice(
            h,
            GlobalEventPayload.SetDeviceServices(listOf(pushGateway(), unknownEntry())),
            at = 11_000L,
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(node))
        assertEquals(
            mapOf(h.oldPhone.deviceId to listOf(pushGateway(), unknownEntry())),
            h.identityRepo.getActiveDeviceServices(),
        )
    }

    @Test
    fun commit_newerListWithoutTheGateway_withdrawsIt() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        runCurrent()

        storeFromGenesisDevice(h, GlobalEventPayload.SetDeviceServices(listOf(unknownEntry())), at = 12_000L)
        runCurrent()

        assertEquals(
            mapOf(h.oldPhone.deviceId to listOf(unknownEntry())),
            h.identityRepo.getActiveDeviceServices(),
        )
    }

    @Test
    fun publishSetDeviceServices_unknownKind_isRefusedAndAppendsNothing() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val stored = h.messageRepo.findAllInRoom(RoomId.GLOBAL).size

        assertFailsWith<IllegalArgumentException> {
            h.projector.publishSetDeviceServices(listOf(pushGateway(), unknownEntry()))
        }

        assertEquals(stored, h.messageRepo.findAllInRoom(RoomId.GLOBAL).size)
    }

    @Test
    fun publishSetPushTarget_fcm_commitsItAndEmitsPushTargetChanged() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()

        val target = PushTarget.Fcm("project", "fcm-token")
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(target)
        runCurrent()

        assertEquals(target, h.identityRepo.getPushTarget(h.oldPhone.deviceId))
        assertEquals(
            listOf(IdentityStateChange.PushTargetChanged(h.oldPhone.deviceId)),
            h.seen.filterIsInstance<IdentityStateChange.PushTargetChanged>(),
        )
    }

    @Test
    fun publishSetPushTarget_null_clearsTheTarget() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()

        h.tickTo(12_000L)
        h.projector.publishSetPushTarget(null)
        runCurrent()

        assertNull(h.identityRepo.getPushTarget(h.oldPhone.deviceId))
        assertEquals(2, h.seen.count { it is IdentityStateChange.PushTargetChanged })
    }

    @Test
    fun commit_pushTargetOfUnknownKindAfterATarget_leavesNoTarget() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()

        val node = storeFromGenesisDevice(
            h,
            GlobalEventPayload.SetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2))),
            at = 12_000L,
        )
        runCurrent()

        assertEquals(VerificationState.VERIFIED, h.verdictOf(node))
        assertNull(h.identityRepo.getPushTarget(h.oldPhone.deviceId))
    }

    @Test
    fun publishSetPushTarget_unknownKind_isRefusedAndAppendsNothing() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val stored = h.messageRepo.findAllInRoom(RoomId.GLOBAL).size

        assertFailsWith<IllegalArgumentException> {
            h.projector.publishSetPushTarget(PushTarget.Unknown(9, byteArrayOf(1, 2)))
        }

        assertEquals(stored, h.messageRepo.findAllInRoom(RoomId.GLOBAL).size)
    }

    @Test
    fun commit_bannedDevice_clearsItsServicesAndPushTargetAndEmitsBothChanges() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        h.tickTo(11_000L)
        val (_, member) = h.sponsoredMember("member")
        runCurrent()
        h.become(member, admin = false)
        h.tickTo(12_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        h.projector.publishSetPushTarget(PushTarget.Fcm("project", "fcm-token"))
        runCurrent()
        assertTrue(member.deviceId in h.identityRepo.getActiveDeviceServices())
        assertNotNull(h.identityRepo.getPushTarget(member.deviceId))
        h.seen.clear()

        h.become(h.oldPhone, admin = true)
        h.tickTo(13_000L)
        h.projector.publishRemoveDevice(member.deviceId)
        runCurrent()

        assertEquals(IdentityStatus.BANNED, h.identityRepo.getDeviceStatus(member.deviceId))
        assertNull(h.identityRepo.getPushTarget(member.deviceId))
        assertTrue(member.deviceId !in h.identityRepo.getActiveDeviceServices())
        assertContains(h.seen, IdentityStateChange.DeviceRemoved(member.deviceId))
        assertContains(h.seen, IdentityStateChange.DeviceServicesChanged(member.deviceId))
        assertContains(h.seen, IdentityStateChange.PushTargetChanged(member.deviceId))
    }

    @Test
    fun commit_bootBaseline_commitsStoredServicesAndTargetSilently() = runTest {
        val h = newHarness()
        h.startIn(backgroundScope)
        h.genesis()
        runCurrent()
        val target = PushTarget.Fcm("project", "fcm-token")
        h.tickTo(11_000L)
        h.projector.publishSetDeviceServices(listOf(pushGateway()))
        h.projector.publishSetPushTarget(target)
        runCurrent()

        val rebooted = Harness(h.crypto, h.account, h.oldPhone)
        for (row in h.messageRepo.findAllInRoom(RoomId.GLOBAL)) {
            rebooted.messageRepo.insert(row.payload, row.isOrphaned, row.ancestryComplete, VerificationState.PENDING)
        }
        rebooted.startIn(backgroundScope)
        runCurrent()

        assertEquals(
            listOf<DeviceService>(pushGateway()),
            rebooted.identityRepo.getActiveDeviceServices()[h.oldPhone.deviceId],
        )
        assertEquals(target, rebooted.identityRepo.getPushTarget(h.oldPhone.deviceId))
        assertTrue(
            rebooted.seen.none {
                it is IdentityStateChange.DeviceServicesChanged || it is IdentityStateChange.PushTargetChanged
            },
        )
    }
}
