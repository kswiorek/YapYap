package org.yapyap.orchestrator.runtime.space

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.orchestrator.dag.DagException
import org.yapyap.orchestrator.dag.RoomCreatedDraft
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.space.SpaceReconciler
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MediaEntry
import org.yapyap.protocol.envelopes.MetadataEntry
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.MessageAck
import org.yapyap.testfixtures.FakeMessageRepository
import org.yapyap.testfixtures.NoopMessageCarrier
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.epochSeconds
import kotlin.uuid.Uuid

internal enum class Write {
    SPACE_CREATED, ROOM_CREATED, MEMBER_ADD, MEMBER_REMOVE, ADD_ADMIN, REMOVE_ADMIN, MEMBER_INVITE, MEMBER_BAN,
    MEMBER_UNBAN, SETTING, MEMBER_JOIN, SPACE_METADATA, SPACE_ROOM_LINK, SPACE_ROOM_ACCESS, SPACE_ROOM_SETTING, SPACE_ROOM_METADATA,
    ROLE_CREATED, ROLE_METADATA, ROLE_ASSIGN, ROLE_UNASSIGN, ROLE_DELETED,
}

/** One publish the service made: what, where, to whom, citing which control node, and the id it got back. */
internal data class Written(
    val kind: Write,
    val roomId: RoomId,
    val target: AccountId?,
    val cause: MessageId?,
    val id: MessageId,
    val detail: Any? = null,
)

/** An offer the service sent, in the same journal as the writes so a test can read the order of both. */
internal data class SentOffer(val target: AccountId, val offer: SpaceOfferPayload.Offer)

/**
 * Projector double: every publish appends a stand-in node on top of the room's frontier in [messages] (so the
 * frontiers the service reads are real) and is recorded in [journal]. [failOn] makes the next publish of that
 * kind throw an unchainable frontier.
 */
internal class RecordingSpaceProjector(
    private val messages: FakeMessageRepository,
    private val author: AccountId,
    val journal: MutableList<Any>,
) : NoopRoomEventProjector() {
    var createdRoomId: RoomId = RoomId(Uuid.random())
    var createdSpaceId: SpaceId = SpaceId(RoomId(Uuid.random()))
    var onSpaceCreated: suspend (SpaceId) -> Unit = {}
    var failOn: Write? = null

    /** Runs after each recorded write, so a test can commit what the real projector's fold would. */
    var afterWrite: suspend (Written) -> Unit = {}
    private var tick = 1L

    val writes: List<Written> get() = journal.filterIsInstance<Written>()

    /** Appends a stand-in node to [roomId] on top of its frontier and returns its id. */
    suspend fun append(roomId: RoomId): MessageId {
        val id = MessageId(Uuid.random())
        val parents = messages.findRoomFrontier(roomId).map { it.payload.messageId }
        messages.insert(
            DagPayload.Text(id, roomId, author, PeerId("space-device"), parents, epochSeconds(tick++), "node"),
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED,
        )
        return id
    }

    private suspend fun record(
        kind: Write,
        roomId: RoomId,
        target: AccountId? = null,
        cause: MessageId? = null,
        detail: Any? = null,
    ): MessageId {
        if (failOn == kind) throw DagException.FrontierUnavailable(roomId)
        val id = append(roomId)
        val written = Written(kind, roomId, target, cause, id, detail)
        journal += written
        afterWrite(written)
        return id
    }

    override suspend fun publishRoomCreated(draft: RoomCreatedDraft): RoomId {
        record(Write.ROOM_CREATED, createdRoomId, detail = draft)
        return createdRoomId
    }

    override suspend fun publishSpaceCreated(name: String): SpaceId {
        record(Write.SPACE_CREATED, createdSpaceId.roomId, detail = name)
        onSpaceCreated(createdSpaceId)
        return createdSpaceId
    }

    override suspend fun publishMemberAdd(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.MEMBER_ADD, roomId, targetAccountId, cause)

    override suspend fun publishMemberRemove(
        roomId: RoomId,
        targetAccountId: AccountId,
        successorAccountId: AccountId?,
        cause: MessageId?,
    ) = record(Write.MEMBER_REMOVE, roomId, targetAccountId, cause, detail = successorAccountId)

    override suspend fun publishAddAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.ADD_ADMIN, roomId, targetAccountId, cause)

    override suspend fun publishRemoveAdmin(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.REMOVE_ADMIN, roomId, targetAccountId, cause)

    override suspend fun publishMemberInvite(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.MEMBER_INVITE, roomId, targetAccountId, cause)

    override suspend fun publishMemberBan(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.MEMBER_BAN, roomId, targetAccountId, cause)

    override suspend fun publishMemberUnban(roomId: RoomId, targetAccountId: AccountId, cause: MessageId?) =
        record(Write.MEMBER_UNBAN, roomId, targetAccountId, cause)

    override suspend fun publishSetting(roomId: RoomId, setting: SettingEntry, cause: MessageId?) =
        record(Write.SETTING, roomId, cause = cause, detail = setting)

    /** Recorded like every write, and stored as the real orphan `MemberJoin` the service reads back as outstanding. */
    override suspend fun publishMemberJoin(
        roomId: RoomId,
        parents: List<MessageId>,
        candidates: Set<AccountId>,
    ): MessageId {
        if (failOn == Write.MEMBER_JOIN) throw DagException.FrontierUnavailable(roomId)
        val id = MessageId(Uuid.random())
        messages.insert(
            DagPayload.RoomEvent(
                messageId = id,
                roomId = roomId,
                senderAccountId = author,
                authorDeviceId = PeerId("space-device"),
                prevIds = parents,
                createdAt = epochSeconds(tick++),
                eventBytes = RoomEventPayload.MemberJoin().encode(),
            ),
            isOrphaned = true,
            ancestryComplete = false,
            verificationState = VerificationState.VERIFIED,
        )
        val written = Written(Write.MEMBER_JOIN, roomId, null, null, id, parents to candidates)
        journal += written
        afterWrite(written)
        return id
    }

    /** The media entries of each space metadata write, in order. */
    val spaceMedia = mutableListOf<List<MediaEntry>>()

    override suspend fun publishSpaceMetadata(
        spaceId: SpaceId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>
    ): MessageId {
        spaceMedia += media
        return record(Write.SPACE_METADATA, spaceId.roomId, detail = entries)
    }

    override suspend fun publishSpaceRoomLink(spaceId: SpaceId, roomId: RoomId, roomType: RoomType) =
        record(Write.SPACE_ROOM_LINK, spaceId.roomId, detail = roomId to roomType)

    override suspend fun publishSpaceRoomAccess(
        spaceId: SpaceId,
        roomId: RoomId,
        roleId: RoleId,
        bits: Set<AccessBit>
    ) =
        record(Write.SPACE_ROOM_ACCESS, spaceId.roomId, detail = Triple(roomId, roleId, bits))

    override suspend fun publishSpaceRoomSetting(spaceId: SpaceId, roomId: RoomId, setting: SettingEntry) =
        record(Write.SPACE_ROOM_SETTING, spaceId.roomId, detail = roomId to setting)

    override suspend fun publishRoleCreated(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>) =
        record(Write.ROLE_CREATED, spaceId.roomId, detail = roleId to entries)

    override suspend fun publishRoleMetadata(spaceId: SpaceId, roleId: RoleId, entries: List<MetadataEntry>) =
        record(Write.ROLE_METADATA, spaceId.roomId, detail = roleId to entries)

    override suspend fun publishRoleAssign(spaceId: SpaceId, account: AccountId, roleId: RoleId) =
        record(Write.ROLE_ASSIGN, spaceId.roomId, account, detail = roleId)

    override suspend fun publishRoleUnassign(spaceId: SpaceId, account: AccountId, roleId: RoleId) =
        record(Write.ROLE_UNASSIGN, spaceId.roomId, account, detail = roleId)

    override suspend fun publishRoleDeleted(spaceId: SpaceId, roleId: RoleId) =
        record(Write.ROLE_DELETED, spaceId.roomId, detail = roleId)

    override suspend fun publishSpaceRoomMetadata(
        spaceId: SpaceId,
        roomId: RoomId,
        entries: List<MetadataEntry>,
        media: List<MediaEntry>,
    ) = record(Write.SPACE_ROOM_METADATA, spaceId.roomId, detail = roomId to entries)

    override suspend fun publishPin(roomId: RoomId, target: MessageId, op: MarkOp): MessageId =
        error("not used by the space service")
}

internal class RecordingOfferCarrier(private val journal: MutableList<Any>) : NoopMessageCarrier() {
    /** Push ACKs a test makes arrive. */
    val acks = MutableSharedFlow<MessageAck>()
    override val deliveries: Flow<MessageAck> = acks

    override suspend fun sendSpaceOffer(target: AccountId, offer: SpaceOfferPayload.Offer): AccountPushReport {
        journal += SentOffer(target, offer)
        return super.sendSpaceOffer(target, offer)
    }
}

/** A reconcile pass the service requested, in the same journal as the writes. */
internal data class Reconciled(val spaceId: SpaceId)

/**
 * Records each requested pass in [journal]; the room events a real pass writes are the reconciler's own tests, so
 * a test that needs them stands in for the pass with [onReconcile].
 */
internal class RecordingSpaceReconciler(private val journal: MutableList<Any>) : SpaceReconciler {
    var onReconcile: suspend (SpaceId) -> Unit = {}

    override fun start(scope: CoroutineScope) = Unit

    override suspend fun stop() = Unit

    override suspend fun reconcile(spaceId: SpaceId) {
        journal += Reconciled(spaceId)
        onReconcile(spaceId)
    }
}
