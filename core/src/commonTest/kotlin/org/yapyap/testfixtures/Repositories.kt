package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.crypto.identity.LocalKeys
import org.yapyap.crypto.identity.LocalSignedPreKey
import org.yapyap.crypto.identity.PeerKeys
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.keys.EncryptionPrivateKey
import org.yapyap.crypto.keys.SigningPrivateKey
import org.yapyap.crypto.signature.AuthorshipOutcome
import org.yapyap.crypto.signature.SignatureProvider
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.orchestrator.store.AttachmentOrigin
import org.yapyap.orchestrator.store.CausalHoldRepository
import org.yapyap.orchestrator.store.DirectRelationWrite
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.Gap
import org.yapyap.orchestrator.store.HeldHistory
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.orchestrator.store.MessageDeliveryRepository
import org.yapyap.orchestrator.store.MessageMark
import org.yapyap.orchestrator.store.MessageProjection
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.orchestrator.store.MessageSearchQuery
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.Room
import org.yapyap.orchestrator.store.RoomContentFlags
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomRepository
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.DeviceDirectory
import org.yapyap.routing.router.DeviceRole
import org.yapyap.routing.router.DeviceRouteStore
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Shared pure-Kotlin in-memory repositories and fakes for commonTest.
 *
 * Extracted from [org.yapyap.orchestrator.dag.DefaultDagEngineTest] so the sync,
 * messaging and dag tests can reuse them instead of duplicating private copies.
 */

private fun DagPayload.isMark(): Boolean = this is DagPayload.Reaction || this is DagPayload.Pin

/** Mirrors the render predicate `verification_state NOT IN ('REJECTED', 'UNSUPPORTED')`. */
private fun VerificationState.isHidden(): Boolean =
    this == VerificationState.REJECTED || this == VerificationState.UNSUPPORTED

internal class FakeMessageRepository : MessageRepository {
    val byId = mutableMapOf<MessageId, StoredMessage>()
    private val parentIds = mutableMapOf<MessageId, MutableList<MessageId>>()

    /** `message_attachments` columns as the DAG insert writes them (payload stays source of truth). */
    private val attachments = mutableMapOf<MessageId, MutableList<MessageAttachment>>()

    /** Wired by tests exercising the removal-boundary render queries. */
    var roomRepository: FakeRoomRepository? = null

    override suspend fun insert(
        payload: DagPayload,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
        verificationState: VerificationState,
    ): Boolean {
        if (byId.containsKey(payload.messageId)) {
            // INSERT OR IGNORE semantics — duplicated key is a no-op.
            return true
        }
        byId[payload.messageId] = StoredMessage(payload, isOrphaned, verificationState, ancestryComplete)
        val parents = parentIds.getOrPut(payload.messageId) { mutableListOf() }
        payload.prevIds.filter { it !in parents }.forEach { parents += it }
        (payload as? DagPayload.Text)?.attachments?.forEach {
            val rows = attachments.getOrPut(payload.messageId) { mutableListOf() }
            if (rows.none { row -> row.fileId == it.fileId }) rows += it
        }
        return true
    }

    override suspend fun findMessageIdsByFileId(fileId: FileId): List<MessageId> =
        attachments.filter { (_, rows) -> rows.any { it.fileId == fileId } }.keys.toList()

    /**
     * Mirrors `selectFileSenders` (`GROUP BY sender_account_id ORDER BY MIN(created_at), MIN(id)`):
     * one row per sender, each column's MIN taken over that sender's messages separately, so a
     * later message's smaller id sets the tie-break among same-second messages.
     */
    override suspend fun findFileSenders(fileId: FileId): List<AccountId> =
        referencingMessages(fileId)
            .groupBy { it.payload.senderAccountId }
            .entries
            .sortedWith(
                compareBy(
                    { entry -> entry.value.minOf { it.payload.createdAt } },
                    { entry -> entry.value.minOf { it.payload.messageId } },
                )
            )
            .map { it.key }

    /** Mirrors `selectFileAttachment`: the earliest message's attachment row, no payload decode. */
    override suspend fun findFileAttachment(fileId: FileId): MessageAttachment? =
        referencingMessages(fileId).firstNotNullOfOrNull { stored ->
            attachments[stored.payload.messageId]?.firstOrNull { it.fileId == fileId }
        }

    /** Mirrors `selectFileOrigins`: per file, the earliest message attaching it. */
    override suspend fun findFileOrigins(): List<AttachmentOrigin> =
        attachments.values.flatten().map { it.fileId }.distinct().map { fileId ->
            val stored = referencingMessages(fileId).first()
            AttachmentOrigin(
                fileId = fileId,
                messageId = stored.payload.messageId,
                roomId = stored.payload.roomId,
                senderAccountId = stored.payload.senderAccountId,
                createdAt = stored.payload.createdAt,
            )
        }

    /** Messages referencing [fileId] in the SQL order: `(created_at, message_id)` ascending. */
    private fun referencingMessages(fileId: FileId): List<StoredMessage> =
        byId.values
            .filter { stored -> attachments[stored.payload.messageId]?.any { it.fileId == fileId } == true }
            .sortedWith(compareBy({ it.payload.createdAt }, { it.payload.messageId }))

    override suspend fun findById(messageId: MessageId): StoredMessage? = byId[messageId]

    override suspend fun findRoomFrontier(roomId: RoomId, excluding: MessageId?): List<StoredMessage> =
        frontierWithout(roomId, excluding?.let { findDescendantsOrSelf(it) }.orEmpty())

    override suspend fun findHeldHistory(roomId: RoomId): HeldHistory {
        val inRoom = byId.values.filter { it.payload.roomId == roomId }
        val shown = inRoom.filterNot { it.verificationState.isHidden() }
        val followed = shown.flatMap { it.payload.prevIds }.toSet()
        return HeldHistory(
            frontier = findRoomFrontier(roomId).map { it.payload.messageId }.toSet(),
            tips = shown.filter { it.payload.messageId !in followed },
            missing = inRoom.flatMap { it.payload.prevIds }.filter { it !in byId }.toSet(),
        )
    }

    override suspend fun findDescendantsOrSelf(messageId: MessageId): Set<MessageId> {
        if (messageId !in byId) return emptySet()
        val found = linkedSetOf(messageId)
        var grew = true
        while (grew) {
            grew = false
            for ((child, parents) in parentIds) {
                if (child !in found && parents.any { it in found }) grew = found.add(child) || grew
            }
        }
        return found
    }

    private fun frontierWithout(roomId: RoomId, excluded: Set<MessageId>): List<StoredMessage> {
        // Mirror selectRoomFrontier: VERIFIED-chainable messages no VERIFIED-chainable
        // message references as a parent. PENDING tips are never advertised nor built on.
        val chainable = byId.values.filter {
            it.payload.roomId == roomId && it.ancestryComplete && it.verificationState == VerificationState.VERIFIED &&
                it.payload.messageId !in excluded
        }
        val referenced = chainable
            .flatMap { child -> parentIds[child.payload.messageId].orEmpty() }
            .toSet()
        return chainable.filter { it.payload.messageId !in referenced }
    }

    override suspend fun findParents(messageId: MessageId): List<MessageId> =
        parentIds[messageId].orEmpty().toList()

    override suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean {
        if (messageId == of) return true
        val visited = HashSet<MessageId>()
        val queue = ArrayDeque<MessageId>()
        visited.add(of)
        queue.add(of)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val storedParents = parentIds[id]
            val payloadParents = byId[id]?.payload?.prevIds.orEmpty()
            val parents =
                if (storedParents != null) (storedParents + payloadParents).toSet() else payloadParents.toSet()
            for (parent in parents) {
                if (parent == messageId) return true
                if (visited.add(parent)) queue.add(parent)
            }
        }
        return false
    }

    /** Ancestor closures over the stored parent edges and the payloads' `prevIds`, as the SQL walks them. */
    private fun closureOf(node: MessageId): Set<MessageId> {
        val seen = HashSet<MessageId>()
        val pending = ArrayDeque<MessageId>()
        if (node in byId) pending.add(node)
        while (pending.isNotEmpty()) {
            val id = pending.removeLast()
            if (!seen.add(id)) continue
            pending.addAll(parentIds[id].orEmpty() + byId[id]?.payload?.prevIds.orEmpty())
        }
        return seen
    }

    override suspend fun findAncestorClosure(messageId: MessageId, excluding: MessageId?): List<StoredMessage> {
        val held = excluding?.let { closureOf(it) }.orEmpty()
        return (closureOf(messageId) - held).mapNotNull { byId[it] }
    }

    override suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage> =
        byId.values.filter { row ->
            row.payload.roomId == roomId && parentId in parentIds[row.payload.messageId].orEmpty()
        }

    override suspend fun findRoomEventsBySender(roomId: RoomId, sender: AccountId): List<StoredMessage> =
        byId.values.filter {
            val payload = it.payload
            payload is DagPayload.RoomEvent && payload.roomId == roomId && payload.senderAccountId == sender
        }

    override suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage> =
        byId.values
            .filter { it.payload.roomId == roomId }
            .sortedWith(
                compareByDescending<StoredMessage> { it.payload.createdAt }
                    .thenByDescending { it.payload.messageId }
            )

    override suspend fun renderableMessagesInRoom(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> = renderablePage(roomId, threadRoot = null, limit, cursor)

    override suspend fun renderableThreadMessages(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> = renderablePage(roomId, threadRoot, limit, cursor)

    override suspend fun renderableMessagesInRoomAfter(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> = renderablePageAfter(roomId, threadRoot = null, limit, cursor)

    override suspend fun renderableCallNodes(roomId: RoomId): List<DagPayload.Call> =
        renderableRows(roomId).mapNotNull { it.payload as? DagPayload.Call }
            .sortedWith(compareBy<DagPayload.Call> { it.createdAt }.thenBy { it.messageId })

    override suspend fun renderableThreadMessagesAfter(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> = renderablePageAfter(roomId, threadRoot, limit, cursor)

    override suspend fun threadSummaries(roomId: RoomId, threadRoot: MessageId?): List<ThreadSummary> =
        renderableRows(roomId)
            .mapNotNull { row -> (row.payload as? DagPayload.Text)?.takeIf { it.threadRoot != null } }
            .filter { threadRoot == null || it.threadRoot == threadRoot }
            .groupBy { it.threadRoot!! }
            .map { (root, texts) ->
                val ordered = texts.sortedWith(compareBy<DagPayload.Text> { it.createdAt }.thenBy { it.messageId })
                ThreadSummary(
                    root,
                    ordered.firstNotNullOfOrNull { it.threadName },
                    texts.size,
                    ordered.last().createdAt
                )
            }
            .sortedByDescending { it.lastActivity }

    /** Mirrors the SQL: the main chat leaves thread messages out; a thread page holds only its own. */
    private suspend fun renderablePage(
        roomId: RoomId,
        threadRoot: MessageId?,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> {
        val all = renderableRows(roomId)
            .filter { row -> (row.payload as? DagPayload.Text)?.threadRoot == threadRoot }
            .sortedWith(
                compareByDescending<StoredMessage> { it.payload.createdAt }
                    .thenByDescending { it.payload.messageId }
            )
        val filtered = if (cursor == null) {
            all
        } else {
            all.filter { row ->
                val rowCreated = row.payload.createdAt
                val rowId = row.payload.messageId
                rowCreated < cursor.createdAt ||
                        (rowCreated == cursor.createdAt && rowId < cursor.messageId)
            }
        }
        return filtered.take(limit)
    }

    private suspend fun renderablePageAfter(
        roomId: RoomId,
        threadRoot: MessageId?,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> =
        renderableRows(roomId)
            .filter { row -> (row.payload as? DagPayload.Text)?.threadRoot == threadRoot }
            .filter { row ->
                row.payload.createdAt > cursor.createdAt ||
                        (row.payload.createdAt == cursor.createdAt && row.payload.messageId > cursor.messageId)
            }
            .sortedWith(compareBy<StoredMessage> { it.payload.createdAt }.thenBy { it.payload.messageId })
            .take(limit)

    private suspend fun renderableRows(roomId: RoomId): List<StoredMessage> =
        byId.values.filter { row -> row.payload.roomId == roomId && isRenderableRow(row) }

    override suspend fun isRenderable(roomId: RoomId, messageId: MessageId): Boolean {
        val row = byId[messageId] ?: return false
        return row.payload.roomId == roomId && isRenderableRow(row)
    }

    override suspend fun renderableAmong(roomId: RoomId, messageIds: Collection<MessageId>): Set<MessageId> =
        messageIds.filter { isRenderable(roomId, it) }.toSet()

    /** Mirrors the SQL render predicate: not hidden, not INVALID, not a mark, and visible by membership. */
    private suspend fun isRenderableRow(row: StoredMessage): Boolean =
        !row.payload.isMark() && isVisibleRow(row)

    /** [isRenderableRow] without the mark exclusion: a mark counts only while its own row is visible. */
    private suspend fun isVisibleRow(row: StoredMessage): Boolean =
        !row.verificationState.isHidden() &&
                row.authorization != MessageAuthorization.INVALID &&
                isVisible(row.payload.roomId, row.payload.senderAccountId, row.payload.messageId)

    private suspend fun isVisible(roomId: RoomId, sender: AccountId, messageId: MessageId): Boolean {
        // Mirror the SQL visibility predicate: an ACTIVE row renders; a REMOVED
        // row renders only inside its removal node's ancestor closure (the member
        // era); no row never renders. The closure walks stored parent edges from
        // the removal node — orphans from removed authors are unreachable from a
        // chainable root, so no explicit orphan check is needed.
        val rooms = roomRepository
            ?: error("FakeMessageRepository.roomRepository must be wired for renderable queries")
        val member = rooms.memberRowOf(roomId, sender) ?: return false
        if (member.status == RoomMemberStatus.ACTIVE) return true
        val removalNode = member.removalNodeId ?: return false
        val seen = HashSet<MessageId>()
        val queue = ArrayDeque<MessageId>()
        seen.add(removalNode)
        queue.add(removalNode)
        while (queue.isNotEmpty()) {
            for (parent in parentIds[queue.removeFirst()].orEmpty()) {
                if (seen.add(parent)) queue.add(parent)
            }
        }
        return messageId in seen
    }

    /** Mirrors the SQL's visibility, terms, newest-first order and cursor; the fake does not drop accents. */
    override suspend fun searchRenderable(
        query: String,
        roomId: RoomId?,
        cursor: MessageCursor?,
        limit: Int,
    ): List<StoredMessage> {
        val terms = MessageSearchQuery.terms(query)
        if (terms.isEmpty()) return emptyList()
        val hits = mutableListOf<StoredMessage>()
        for (row in byId.values) {
            val document = MessageProjection.of(row.payload).searchDocument ?: continue
            if (roomId != null && row.payload.roomId != roomId) continue
            if (!isRenderableRow(row)) continue
            val words = MessageSearchQuery.terms("${document.body} ${document.threadName.orEmpty()} ${document.fileNames}")
                
            if (terms.all { term -> words.any { it.startsWith(term) } }) hits += row
        }
        return hits
            .sortedWith(compareByDescending<StoredMessage> { it.payload.createdAt }.thenByDescending { it.payload.messageId })
            .filter { row ->
                cursor == null || row.payload.createdAt < cursor.createdAt ||
                        (row.payload.createdAt == cursor.createdAt && row.payload.messageId < cursor.messageId)
            }
            .take(limit)
    }

    override suspend fun hasMessages(roomId: RoomId): Boolean =
        byId.values.any { it.payload.roomId == roomId }

    override suspend fun hasVerifiedGenesis(roomId: RoomId): Boolean = byId.values.any {
        it.payload.roomId == roomId && it.payload is DagPayload.RoomEvent && it.payload.prevIds.isEmpty() &&
                it.verificationState == VerificationState.VERIFIED
    }

    override suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage> =
        // Mirror selectFoldableInRoom: VERIFIED ∧ stored flag, all payload types.
        byId.values.filter {
            it.payload.roomId == roomId &&
                    it.ancestryComplete &&
                    it.verificationState == VerificationState.VERIFIED
        }

    override suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(isOrphaned = isOrphaned)
    }

    override suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(ancestryComplete = complete)
    }

    override suspend fun updateVerificationState(messageId: MessageId, state: VerificationState) {
        val row = byId[messageId] ?: return
        byId[messageId] = row.copy(verificationState = state)
    }

    fun updateAuthorization(messageIds: Collection<MessageId>, value: MessageAuthorization) {
        for (id in messageIds) {
            val row = byId[id] ?: continue
            byId[id] = row.copy(authorization = value)
        }
    }

    /** Mirrors `message_reactions` + `selectMarksForTargets`: the group winners, derived on read. */
    override suspend fun marksOf(roomId: RoomId, targets: Collection<MessageId>): List<MessageMark> =
        markWinners(roomId)
            .filter { (mark, winner) -> mark.target in targets && winner.isRenderableWinningAdd() }
            .map { it.first }

    override suspend fun pinnedMessages(roomId: RoomId): List<StoredMessage> =
        markWinners(roomId)
            .filter { (mark, winner) -> mark.type == DagPayloadType.PIN && winner.isRenderableWinningAdd() }
            .mapNotNull { (mark, _) -> byId[mark.target]?.takeIf { it.payload.roomId == roomId && isRenderableRow(it) } }

    private suspend fun StoredMessage.isRenderableWinningAdd(): Boolean =
        markOp() == MarkOp.ADD &&
                (payload.payloadType != DagPayloadType.PIN || authorization == MessageAuthorization.VALID) &&
                isVisibleRow(this)

    private fun StoredMessage.markOp(): MarkOp? =
        (payload as? DagPayload.Reaction)?.op ?: (payload as? DagPayload.Pin)?.op

    /**
     * Per (target, key, author) REACTION group and per target PIN group of [roomId]: the maximal node by ancestry
     * with the highest id, the mark named for the winner's author.
     */
    private suspend fun markWinners(roomId: RoomId): List<Pair<MessageMark, StoredMessage>> {
        val members = byId.values.filter {
            it.payload.roomId == roomId && it.payload.isMark() && !it.verificationState.isHidden() &&
                    it.authorization != MessageAuthorization.INVALID
        }
        val winners = members.groupBy { it.groupKey() }.values.map { group ->
            val maximal = group.filter { node ->
                group.none { other ->
                    other.payload.messageId != node.payload.messageId &&
                            isAncestorOrSelf(node.payload.messageId, other.payload.messageId)
                }
            }
            maximal.maxBy { it.payload.messageId }
        }
        return winners
            .map { winner ->
                val group = winner.groupKey()
                MessageMark(group.target, group.type, group.key, winner.payload.senderAccountId) to winner
            }
            .sortedWith(compareBy({ it.second.payload.createdAt }, { it.second.payload.messageId }))
    }

    /** A null [author] is a PIN group, which spans every author. */
    private data class MarkGroupKey(
        val author: AccountId?,
        val type: DagPayloadType,
        val target: MessageId,
        val key: String
    )

    private fun StoredMessage.groupKey(): MarkGroupKey {
        val reaction = payload as? DagPayload.Reaction
        val pin = payload as? DagPayload.Pin
        return MarkGroupKey(
            payload.senderAccountId.takeIf { pin == null },
            payload.payloadType,
            checkNotNull(reaction?.target ?: pin?.target),
            reaction?.key ?: "",
        )
    }

    override suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage> =
        byId.values
            .filter { it.payload.authorDeviceId == deviceId && it.verificationState == VerificationState.PENDING }
            .toList()

    override suspend fun findAllPending(): List<StoredMessage> =
        byId.values.filter { it.verificationState == VerificationState.PENDING }.toList()

    override suspend fun findAllUnsupportedInRooms(): List<StoredMessage> =
        byId.values
            .filter { it.verificationState == VerificationState.UNSUPPORTED && it.payload.roomId != RoomId.GLOBAL }
            .toList()

    /** The DMs' `RelationSet` writes the friend service reads, set by the test. */
    val relationWriteRows = mutableListOf<DirectRelationWrite>()

    override suspend fun relationWrites(local: AccountId, roomId: RoomId?): List<DirectRelationWrite> =
        relationWriteRows.filter { roomId == null || it.roomId == roomId }

    override suspend fun contentFlags(local: AccountId, roomId: RoomId?): Map<RoomId, RoomContentFlags> =
        byId.values.filter { it.payload.roomId != RoomId.GLOBAL && (roomId == null || it.payload.roomId == roomId) }
            .groupBy { it.payload.roomId }
            .mapValues { (_, rows) ->
                val verified = rows.filter { it.verificationState == VerificationState.VERIFIED }
                val content = verified.filter { it.payload is DagPayload.Text || it.payload is DagPayload.Call }
                RoomContentFlags(
                    ownContent = content.any { it.payload.senderAccountId == local },
                    othersContent = content.any { it.payload.senderAccountId != local },
                    ownStart = verified.any {
                        it.payload is DagPayload.RoomEvent && it.payload.prevIds.isEmpty() &&
                                it.payload.senderAccountId == local
                    },
                    hasUnsupported = rows.any { it.verificationState == VerificationState.UNSUPPORTED },
                )
            }
}

/**
 * In-memory [RoomRepository]. Members are provided via the [members] map
 * (roomId -> accountIds, all ACTIVE); defaults to empty when not supplied.
 * Mirrors the SQL semantics: [membersOfRoom] is ACTIVE-only, [removeMember]
 * flips to REMOVED and retains the row, [upsertMember] is an upsert.
 */
internal class FakeRoomRepository(
    private val members: Map<RoomId, List<AccountId>> = emptyMap(),
    private val devicesByAccount: Map<AccountId, List<PeerId>> = emptyMap(),
) : RoomRepository, RoomFoldRowsSink {
    private val cells: MutableMap<Pair<RoomId, AccountId>, RoomMember> =
        members.flatMap { (room, accounts) ->
            accounts.map {
                (room to it) to RoomMember(
                    it,
                    RoomMemberRole.MEMBER,
                    RoomMemberStatus.ACTIVE,
                    accessBits = effectiveBits(RoomMemberRole.MEMBER),
                )
            }
        }.toMap().toMutableMap()
    private val roomsFound = mutableSetOf<RoomId>()
    private val roomCells = mutableMapOf<RoomId, Room>()

    /** What the fold commits for an `ACTIVE` row of a standalone room: members hold the default bits, admins all. */
    private fun effectiveBits(role: RoomMemberRole): Set<AccessBit> =
        if (role == RoomMemberRole.MEMBER) RoomSettings.STANDALONE.defaultBits + AccessBit.READ else AccessBit.entries.toSet()

    override suspend fun membersOfRoom(roomId: RoomId): List<AccountId> =
        cells.filter { (key, cell) -> key.first == roomId && cell.status == RoomMemberStatus.ACTIVE }
            .map { it.key.second }

    override suspend fun memberStatusesOfRoom(roomId: RoomId): List<RoomMember> =
        cells.filter { (key, _) -> key.first == roomId }.values.toList()

    override suspend fun memberStatusesOfRooms(roomIds: Collection<RoomId>): Map<RoomId, List<RoomMember>> =
        roomIds.associateWith { memberStatusesOfRoom(it) }.filterValues { it.isNotEmpty() }

    override suspend fun memberRowOf(roomId: RoomId, accountId: AccountId): RoomMember? = cells[roomId to accountId]

    override suspend fun roomsOfPeer(peerId: PeerId): List<RoomId> {
        // Mirror selectRoomsOfPeer: REMOVED rows never grant sync access.
        // (roomsFound rows have no membership row yet — pre-fold rooms seed the
        // rooms table via ensureRoomExists, so they stay visible here.)
        val activeRooms = cells
            .filter { (_, cell) -> cell.status == RoomMemberStatus.ACTIVE }
            .map { it.key.first }
            .toSet()
        val allRooms = activeRooms + roomsFound
        if (devicesByAccount.isEmpty()) return allRooms.toList()
        val account = devicesByAccount.entries.find { peerId in it.value }?.key ?: return emptyList()
        return allRooms.filter { room ->
            cells[room to account]?.status == RoomMemberStatus.ACTIVE
        }
    }

    override suspend fun roomsOfAccount(accountId: AccountId): List<RoomId> =
        cells.filter { (key, cell) ->
            key.second == accountId && (cell.status == RoomMemberStatus.ACTIVE ||
                (cell.status == RoomMemberStatus.REMOVED && roomCells[key.first]?.type == RoomType.DIRECT))
        }.map { it.key.first }

    override suspend fun ensureRoomExists(roomId: RoomId, type: RoomType, name: String) {
        roomsFound.add(roomId)
        roomCells.getOrPut(roomId) { Room(roomId, null, type, name, RoomSettings.STANDALONE) }
    }

    override suspend fun upsertMember(
        roomId: RoomId,
        accountId: AccountId,
        role: RoomMemberRole,
        status: RoomMemberStatus,
        removalNodeId: MessageId?,
    ) {
        // Mirror INSERT OR REPLACE (upsert, no duplicates).
        cells[roomId to accountId] = RoomMember(
            accountId, role, status, removalNodeId,
            accessBits = if (status == RoomMemberStatus.ACTIVE) effectiveBits(role) else emptySet(),
        )
    }

    override suspend fun removeMember(roomId: RoomId, accountId: AccountId) {
        // Mirror the SQL UPDATE: flip to REMOVED, retain the row (removal-boundary source).
        cells[roomId to accountId]?.let { cells[roomId to accountId] = it.copy(status = RoomMemberStatus.REMOVED) }
    }

    override suspend fun allChatRoomIds(): List<RoomId> =
        (cells.keys.map { it.first } + roomsFound).filter { it != RoomId.GLOBAL }.toSet().toList()

    override suspend fun allChatRooms(): List<Room> = allChatRoomIds().mapNotNull { roomCells[it] }

    /** The relation of each DM, as the fold would commit it; a DM absent here stands at [PairRelation.NONE]. */
    val relations: MutableMap<RoomId, PairRelation> = mutableMapOf()

    override suspend fun directStandings(local: AccountId): List<DirectStanding> =
        roomCells.values.filter { it.type == RoomType.DIRECT && cells[it.roomId to local] != null }.mapNotNull { room ->
            val other = cells.entries.firstOrNull { it.key.first == room.roomId && it.key.second != local }
                ?: return@mapNotNull null
            DirectStanding(
                room.roomId,
                other.key.second,
                other.value.status == RoomMemberStatus.REMOVED,
                relations[room.roomId] ?: PairRelation.NONE,
            )
        }

    override suspend fun roomOf(roomId: RoomId): Room? = roomCells[roomId]

    override suspend fun commitFold(
        roomId: RoomId,
        name: String,
        type: RoomType,
        spaceId: SpaceId?,
        settings: RoomSettings,
        members: Collection<RoomMember>,
        boundaries: Map<Pair<AccountId, AccessBit>, MessageId>,
    ) {
        roomsFound.add(roomId)
        roomCells[roomId] = Room(roomId, spaceId, type, name, settings)
        cells.keys.removeAll { (room, _) -> room == roomId }
        for (member in members) cells[roomId to member.accountId] = member
    }

    override suspend fun roomsOfSpace(spaceId: SpaceId): List<Room> =
        roomCells.values.filter { it.spaceId == spaceId }

    override suspend fun controlRoomIds(): List<RoomId> =
        roomCells.values.filter { it.type == RoomType.SPACE_CONTROL }.map { it.roomId }
}

internal class FakeCausalHoldRepository(
    private val messageRepo: FakeMessageRepository,
) : CausalHoldRepository {
    /** Replaced whole, never changed in place: a test may read while a processor writes. */
    private val rows = MutableStateFlow<List<Gap>>(emptyList())

    override suspend fun insert(
        gapId: Uuid,
        missingPrevId: MessageId,
        orphanedMessageId: MessageId,
        detectedTimestamp: Instant
    ) {
        rows.update { it + Gap(gapId, missingPrevId, orphanedMessageId, detectedTimestamp) }
    }

    override suspend fun findByMissingPrevId(missingPrevId: MessageId): List<Gap> =
        rows.value.filter { it.missingPrevId == missingPrevId }

    override suspend fun findByRoom(roomId: RoomId): List<Gap> =
        // Mirror the SQL JOIN: a causal_hold row belongs to the room of its orphaned message.
        rows.value.filter { row ->
            val orphan = messageRepo.findById(row.orphanedMessageId)
            orphan?.payload?.roomId == roomId
        }

    override suspend fun findAll(): List<Gap> = rows.value

    override suspend fun countByOrphan(orphanedMessageId: MessageId): Long =
        rows.value.count { it.orphanedMessageId == orphanedMessageId }.toLong()

    override suspend fun deleteByMissingPrevId(missingPrevId: MessageId) {
        rows.update { all -> all.filterNot { it.missingPrevId == missingPrevId } }
    }

    override suspend fun deleteByOrphanedMessageId(orphanedMessageId: MessageId) {
        rows.update { all -> all.filterNot { it.orphanedMessageId == orphanedMessageId } }
    }
}

internal class FakeIdentityResolver(
    private val localAccountId: AccountId,
    private val localDeviceId: PeerId,
    private val accountByDevice: Map<PeerId, AccountId> = emptyMap(),
    private val accountStatuses: Map<AccountId, IdentityStatus> = emptyMap(),
    private val localOwner: Boolean = false,
    private val localAdmin: Boolean = false,
) : LocalIdentity, LocalKeys, PeerKeys, DeviceDirectory, DeviceRouteStore {
    override suspend fun getLocalDeviceIdentity(): DeviceIdentity = error("not used")
    override suspend fun getLocalAccountIdentity(): AccountIdentity = error("not used")
    override suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus? = IdentityStatus.ACTIVE
    override suspend fun getAccountStatus(accountId: AccountId): IdentityStatus? =
        accountStatuses[accountId]
    suspend fun isLocalAccountAdmin(): Boolean = localAdmin
    suspend fun isLocalAccountOwner(): Boolean = localOwner
    override suspend fun localDeviceSigningKey(): SigningPrivateKey = error("not used")

    override suspend fun localDeviceEncryptionKey(): EncryptionPrivateKey = error("not used")
    override suspend fun localAccountSigningKey(): SigningPrivateKey = error("not used")
    override suspend fun getLocalDeviceId(): PeerId = localDeviceId
    override suspend fun getLocalAccountId(): AccountId = localAccountId
    override suspend fun resolvePeerIdentity(deviceId: PeerId): DeviceIdentity = error("not used")
    override suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint? = error("not used")
    override suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId> = error("not used")
    suspend fun getAllPeers(): List<PeerId> = error("not used")
    override suspend fun getDeviceRole(deviceId: PeerId): DeviceRole = DeviceRole.USER

    override suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId? =
        accountByDevice[deviceId]
    override suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint) = error("not used")
    override suspend fun resolvePeerPreKeyBundle(deviceId: PeerId): PeerPreKeyBundle =
        error("not used")

    override suspend fun currentSignedPreKeyId(deviceId: PeerId): SignedPreKeyId? =
        error("not used")

    override suspend fun findLocalSignedPreKey(id: SignedPreKeyId): LocalSignedPreKey? = error("not used")

    override suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId> =
        getAllPeers().filter { getDeviceStatus(it) != IdentityStatus.BANNED }

    override suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId> =
        accountIds.flatMap { getAllPeerDevicesForAccount(it, audience) }


    override suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint? = resolveTorEndpointForDevice(deviceId)
    override suspend fun getPushTarget(deviceId: PeerId): PushTarget? = null
    override suspend fun getPushProviders(target: PushTarget): List<PeerId> = emptyList()
    override suspend fun getDeviceType(deviceId: PeerId): DeviceType? = null
}

internal class FakeSignatureProvider : SignatureProvider {
    override suspend fun sign(message: ByteArray): ByteArray = byteArrayOf(0x01, 0x02, 0x03)

    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean = true

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = true
}

internal class FakeRejectingSignatureProvider : SignatureProvider {
    override suspend fun sign(message: ByteArray): ByteArray = byteArrayOf(0x01, 0x02, 0x03)

    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean = false

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = false
}

internal class FakeUnknownAuthorSignatureProvider : SignatureProvider {
    override suspend fun sign(message: ByteArray): ByteArray = byteArrayOf(0x01, 0x02, 0x03)

    override suspend fun verify(deviceId: PeerId, message: ByteArray, signature: ByteArray): Boolean = false

    override suspend fun verifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray,
    ): Boolean = false

    override suspend fun classifyMessageAuthorship(
        accountId: AccountId,
        authorDeviceId: PeerId,
        signedBytes: ByteArray,
        signature: ByteArray?,
    ): AuthorshipOutcome = AuthorshipOutcome.UNKNOWN_AUTHOR
}

/** In-memory [MessageDeliveryRepository]; the undelivered query reads [messages]. */
internal class InMemoryMessageDeliveryRepository(
    private val messages: MessageRepository,
) : MessageDeliveryRepository {
    private val delivered = mutableMapOf<MessageId, MutableSet<AccountId>>()

    override suspend fun markDelivered(messageId: MessageId, accountId: AccountId, at: Instant): Boolean =
        delivered.getOrPut(messageId) { mutableSetOf() }.add(accountId)

    override suspend fun deliveredTo(messageId: MessageId): Set<AccountId> = delivered[messageId].orEmpty().toSet()

    override suspend fun undelivered(
        roomId: RoomId,
        authorAccountId: AccountId,
        accountId: AccountId,
        limit: Int,
    ): List<MessageId> =
        messages.findAllInRoom(roomId)
            .map { it.payload }
            .filter { it.senderAccountId == authorAccountId && accountId !in delivered[it.messageId].orEmpty() }
            .sortedWith(compareByDescending<DagPayload> { it.createdAt }.thenByDescending { it.messageId })
            .take(limit)
            .map { it.messageId }
}
