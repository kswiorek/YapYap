package org.yapyap.orchestrator

import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.metadata.MetadataSubject
import org.yapyap.orchestrator.metadata.StoredMediaRef
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RoomFoldCommit
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.SpaceCommit
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.message.FakeInboundMessagePipeline
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeDagEngine
import org.yapyap.testfixtures.FakeIdentities
import org.yapyap.testfixtures.RecordingGlobalEventProjector
import org.yapyap.testfixtures.RecordingMessageCarrier
import org.yapyap.testfixtures.RecordingRoomEventProjector
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * The world the orchestrator's services run in on one device: the app's stores on an in-memory database, who the device
 * is, and recording doubles for what a service publishes and sends. The helpers write what onboarding and the folds
 * would. Close it from an `@AfterTest`.
 */
internal class ServiceWorld(
    val localAccount: AccountId = AccountId("local-account"),
    val localDevice: PeerId = PeerId("local-device"),
    clock: Clock = FakeClock(),
) : AutoCloseable {
    val stores = TestStores(clock)
    val identities = FakeIdentities(localDevice, localAccount)
    val globalEvents = RecordingGlobalEventProjector()
    val roomEvents = RecordingRoomEventProjector()
    val carrier = RecordingMessageCarrier()
    val pipeline = FakeInboundMessagePipeline()
    val dagEngine = FakeDagEngine()
    val crypto = DefaultCryptoProvider()

    private var keys = 0
    private var seconds = 0L

    override fun close() = stores.close()

    // --- identity ------------------------------------------------------------------------------------------

    /** Writes [account]'s row; the local account's when it is this device's, which is always ACTIVE. */
    suspend fun account(
        account: AccountId,
        role: AccountRole = AccountRole.MEMBER,
        status: IdentityStatus = IdentityStatus.ACTIVE,
        name: String = account.id,
        provisional: Boolean = false,
    ) {
        val record = AccountIdentity(account, name, SigningPublicKey(byteArrayOf(1)))
        if (account == localAccount) {
            require(status == IdentityStatus.ACTIVE)
            stores.identity.insertLocalAccount(record, role, provisional)
        } else {
            stores.identity.insertPeerAccount(record, role, status, name, provisional)
        }
    }

    /** Writes a device of [account], whose row must exist; this device when [device] is [localDevice]. */
    suspend fun device(
        account: AccountId,
        device: PeerId,
        type: DeviceType = DeviceType.DESKTOP,
        provisional: Boolean = false,
    ) {
        keys++
        val identity = DeviceIdentity(
            device,
            SigningPublicKey(byteArrayOf(keys.toByte())),
            EncryptionPublicKey(byteArrayOf(keys.toByte())),
        )
        if (device == localDevice) {
            stores.identity.insertLocalDevice(account, identity, provisional)
        } else {
            val endpoint = TorEndpoint("${device.id}.onion", 80)
            stores.identity.insertPeerDevice(account, type, identity, endpoint, provisional)
        }
    }

    /** The local account and this device. */
    suspend fun local(role: AccountRole = AccountRole.MEMBER, provisional: Boolean = false, name: String = "Zoe") {
        account(localAccount, role, name = name, provisional = provisional)
        device(localAccount, localDevice, provisional = provisional)
    }

    // --- rooms and their logs ------------------------------------------------------------------------------

    /** Commits a room as its fold would. A control room of a space also takes its [catalog]. */
    suspend fun commitRoom(
        roomId: RoomId,
        type: RoomType,
        members: List<RoomMember>,
        name: String = "room",
        space: SpaceId? = null,
        settings: RoomSettings = RoomSettings.STANDALONE,
        relation: PairRelation? = null,
        catalog: SpaceCatalog? = null,
    ) = stores.roomFold.commit(
        RoomFoldCommit(
            roomId = roomId,
            name = name,
            type = type,
            spaceId = space,
            settings = settings,
            members = members,
            boundaries = emptyMap<Pair<AccountId, AccessBit>, MessageId>(),
            relation = relation,
            accountSettings = null,
            space = catalog?.let { SpaceCommit(SpaceId(roomId), it, emptyList()) },
            pinVerdicts = emptyMap(),
        ),
    )

    /** Writes [spaceId]'s catalog alone, leaving its control room as committed. */
    suspend fun catalog(spaceId: SpaceId, catalog: SpaceCatalog) {
        val room = checkNotNull(stores.rooms.roomOf(spaceId.roomId))
        commitRoom(
            spaceId.roomId,
            room.type,
            stores.rooms.memberStatusesOfRoom(spaceId.roomId),
            room.name,
            settings = room.settings,
            catalog = catalog,
        )
    }

    /** A subject's committed metadata under [scope]. */
    suspend fun metadata(
        subject: MetadataSubject,
        scope: RoomId,
        entries: Map<String, String> = emptyMap(),
        media: List<StoredMediaRef> = emptyList(),
    ) = stores.metadata.replace(subject, scope, entries.map { MetadataEntry(it.key, it.value) }, media)

    /** Stores a text of [author]; its parents are [prevIds]. */
    suspend fun text(
        roomId: RoomId,
        author: AccountId,
        state: VerificationState = VerificationState.VERIFIED,
        prevIds: List<MessageId> = emptyList(),
        id: MessageId = MessageId(Uuid.random()),
        at: Instant = epochSeconds(++seconds),
    ): DagPayload {
        val node = DagPayload.Text(id, roomId, author, deviceOf(author), prevIds, at, "hi")
        stores.messages.insert(node, isOrphaned = false, ancestryComplete = true, verificationState = state)
        return node
    }

    /** Stores a room event of [author]; its parents are [prevIds]. An orphan's history has not arrived. */
    suspend fun event(
        roomId: RoomId,
        author: AccountId,
        event: RoomEventPayload = RoomEventPayload.MemberJoin(),
        prevIds: List<MessageId> = emptyList(),
        id: MessageId = MessageId(Uuid.random()),
        orphaned: Boolean = false,
        at: Instant = epochSeconds(++seconds),
    ): DagPayload.RoomEvent {
        val node = DagPayload.RoomEvent(id, roomId, author, deviceOf(author), prevIds, at, event.encode(), byteArrayOf(1))
        stores.messages.insert(node, orphaned, ancestryComplete = !orphaned, VerificationState.VERIFIED)
        return node
    }

    suspend fun frontier(roomId: RoomId): List<MessageId> =
        stores.messages.findRoomFrontier(roomId).map { it.payload.messageId }

    private fun deviceOf(account: AccountId) =
        if (account == localAccount) localDevice else PeerId("device-of-${account.id}")
}
