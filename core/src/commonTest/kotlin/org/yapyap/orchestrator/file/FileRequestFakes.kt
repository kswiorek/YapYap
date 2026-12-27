package org.yapyap.orchestrator.file

import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.orchestrator.store.AttachmentOrigin
import org.yapyap.orchestrator.store.DirectRelationWrite
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.HeldHistory
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.orchestrator.store.MessageMark
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomContentFlags
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.time.Instant

/**
 * In-memory message store: [rows] holds message rows, [attachments] the `message_attachments`
 * pairs, and [seed] writes the columns the DAG insert mirrors from the payload. The
 * request-side lookups read those columns only — the payload is never decoded
 * ([payloadReadable] pins that).
 */
internal class FakeMessageRepository : MessageRepository {
    val rows = mutableMapOf<MessageId, StoredMessage>()
    val attachments = mutableMapOf<FileId, List<MessageId>>()
    val parents = mutableMapOf<MessageId, List<MessageId>>()

    /** `messages` columns the candidate/bytes path reads (no payload decode). */
    private val senders = mutableMapOf<MessageId, AccountId>()
    private val createdAt = mutableMapOf<MessageId, Instant>()

    /** `message_attachments` metadata columns (file_name/mime_type/total_bytes). */
    private val attachmentRows = mutableMapOf<Pair<MessageId, FileId>, MessageAttachment>()

    /** False makes [findById] fail: the request path must not need the payload. */
    var payloadReadable = true

    /** Seeds a message row the way the DAG insert writes it (columns + attachment mirror rows). */
    fun seed(payload: DagPayload, isOrphaned: Boolean = false) {
        rows[payload.messageId] = StoredMessage(payload, isOrphaned = isOrphaned)
        senders[payload.messageId] = payload.senderAccountId
        createdAt[payload.messageId] = payload.createdAt
        (payload as? DagPayload.Text)?.attachments?.forEach { attachment ->
            attachmentRows[payload.messageId to attachment.fileId] = attachment
        }
    }

    override suspend fun insert(
        payload: DagPayload,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
        verificationState: VerificationState
    ): Boolean = error("not used")

    override suspend fun findMessageIdsByFileId(fileId: FileId): List<MessageId> = attachments[fileId].orEmpty()

    /** Mirrors `selectFileSenders`: one row per sender, ordered by that sender's earliest message. */
    override suspend fun findFileSenders(fileId: FileId): List<AccountId> =
        referencingMessages(fileId)
            .groupBy { senders.getValue(it) }
            .entries
            // `GROUP BY sender_account_id ORDER BY MIN(created_at), MIN(id)`: each column is its
            // own MIN over the sender's messages, so same-second ties fall back to the smallest id.
            .sortedWith(
                compareBy(
                    { entry -> entry.value.minOf { id -> createdAt[id] ?: Instant.DISTANT_PAST } },
                    { entry -> entry.value.minOf { id -> id } },
                )
            )
            .map { it.key }

    /** Mirrors `selectFileAttachment`: the earliest message's metadata columns. */
    override suspend fun findFileAttachment(fileId: FileId): MessageAttachment? =
        referencingMessages(fileId).firstNotNullOfOrNull { attachmentRows[it to fileId] }

    override suspend fun findFileOrigins(): List<AttachmentOrigin> = error("not used")

    /** Messages referencing [fileId] in the SQL order: `(created_at, message_id)` ascending. */
    private fun referencingMessages(fileId: FileId): List<MessageId> =
        attachments[fileId].orEmpty().sortedWith(
            compareBy({ createdAt[it] ?: Instant.DISTANT_PAST }, { it })
        )

    override suspend fun findById(messageId: MessageId): StoredMessage? {
        check(payloadReadable) { "findById decodes the payload; the request path must not call it" }
        return rows[messageId]
    }

    override suspend fun findRoomFrontier(roomId: RoomId, excluding: MessageId?): List<StoredMessage> = error("not used")

    override suspend fun findHeldHistory(roomId: RoomId): HeldHistory = error("not used")
    override suspend fun findDescendantsOrSelf(messageId: MessageId): Set<MessageId> = error("not used")
    override suspend fun findParents(messageId: MessageId): List<MessageId> = parents[messageId].orEmpty()
    override suspend fun findAncestorClosure(messageId: MessageId, excluding: MessageId?): List<StoredMessage> =
        error("not used")

    override suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean {
        if (messageId == of) return true
        val visited = HashSet<MessageId>()
        val queue = ArrayDeque<MessageId>()
        visited.add(of)
        queue.add(of)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val storedParents = parents[id].orEmpty()
            val payloadParents = rows[id]?.payload?.prevIds.orEmpty()
            for (parent in (storedParents + payloadParents).toSet()) {
                if (parent == messageId) return true
                if (visited.add(parent)) queue.add(parent)
            }
        }
        return false
    }

    override suspend fun marksOf(roomId: RoomId, targets: Collection<MessageId>): List<MessageMark> =
        error("not used")

    override suspend fun pinnedMessages(roomId: RoomId): List<StoredMessage> = error("not used")
    override suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage> =
        error("not used")

    override suspend fun renderableMessagesInRoom(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?
    ): List<StoredMessage> = error("not used")

    override suspend fun renderableThreadMessages(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> = error("not used")

    override suspend fun renderableMessagesInRoomAfter(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> = error("not used")

    override suspend fun renderableCallNodes(roomId: RoomId): List<DagPayload.Call> = error("not used")

    override suspend fun renderableThreadMessagesAfter(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> = error("not used")

    override suspend fun threadSummaries(roomId: RoomId, threadRoot: MessageId?): List<ThreadSummary> =
        error("not used")

    override suspend fun searchRenderable(
        query: String,
        roomId: RoomId?,
        cursor: MessageCursor?,
        limit: Int,
    ): List<StoredMessage> = error("not used")

    override suspend fun isRenderable(roomId: RoomId, messageId: MessageId): Boolean = error("not used")
    override suspend fun renderableAmong(roomId: RoomId, messageIds: Collection<MessageId>): Set<MessageId> =
        error("not used")
    override suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage> = error("not used")
    override suspend fun findRoomEventsBySender(roomId: RoomId, sender: AccountId): List<StoredMessage> =
        error("not used")
    override suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage> = error("not used")
    override suspend fun hasMessages(roomId: RoomId): Boolean = error("not used")
    override suspend fun hasVerifiedGenesis(roomId: RoomId): Boolean = error("not used")
    override suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean) = error("not used")
    override suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean) = error("not used")
    override suspend fun updateVerificationState(
        messageId: MessageId,
        state: VerificationState
    ) = error("not used")

    override suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage> = error("not used")
    override suspend fun findAllPending(): List<StoredMessage> = error("not used")
    override suspend fun findAllUnsupportedInRooms(): List<StoredMessage> = error("not used")
    override suspend fun contentFlags(local: AccountId, roomId: RoomId?): Map<RoomId, RoomContentFlags> =
        error("not used")

    override suspend fun relationWrites(local: AccountId, roomId: RoomId?): List<DirectRelationWrite> =
        error("not used")
}

internal class FakeRoomRepository(
    memberships: Map<Pair<RoomId, AccountId>, Member> = emptyMap(),
) : RoomRepository {
    val members: MutableMap<Pair<RoomId, AccountId>, Member> = memberships.toMutableMap()

    data class Member(val status: RoomMemberStatus, val removalNodeId: MessageId?)

    override suspend fun membersOfRoom(roomId: RoomId): List<AccountId> =
        members.filter { (key, member) -> key.first == roomId && member.status == RoomMemberStatus.ACTIVE }
            .map { it.key.second }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> = error("not used")
    override suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>> =
        error("not used")

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? =
        members[roomId to accountId]?.let {
            RoomMember(accountId, RoomMemberRole.MEMBER, it.status, it.removalNodeId)
        }

    override suspend fun roomsOfPeer(peerId: PeerId): List<RoomId> = error("not used")
    override suspend fun roomsOfAccount(accountId: AccountId): List<RoomId> = error("not used")
    override suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String) = error("not used")
    override suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?
    ) = error("not used")

    override suspend fun removeMember(roomId: RoomId, accountId: AccountId) = error("not used")
    override suspend fun allChatRoomIds(): List<RoomId> = error("not used")
    override suspend fun allChatRooms(): List<Room> = error("not used")

    override suspend fun directStandings(local: AccountId): List<DirectStanding> = error("not used")
    /** Every room with a membership is an ordinary text room. */
    override suspend fun roomOf(roomId: RoomId): Room? =
        if (members.keys.any { it.first == roomId }) {
            Room(roomId, null, RoomType.TEXT_CHANNEL, "", RoomSettings.STANDALONE)
        } else {
            null
        }

    override suspend fun roomsOfSpace(spaceId: SpaceId): List<Room> = error("not used")

    override suspend fun controlRoomIds(): List<RoomId> = error("not used")
}
