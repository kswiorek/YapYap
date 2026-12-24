package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.persistence.MessageIdAdapter
import org.yapyap.persistence.Messages
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.time.Instant

/**
 * DB row mapped from [org.yapyap.persistence.Messages]: the decoded [DagPayload]
 * plus local-only metadata not carried on the wire.
 */
internal data class StoredMessage(
    val payload: DagPayload,
    val isOrphaned: Boolean,
    val verificationState: VerificationState = VerificationState.VERIFIED,
    /** Transitively complete ancestry (every parent present and itself complete). */
    val ancestryComplete: Boolean = true,
    /** The room fold's verdict on a PIN node; null = not judged (or not a pin). */
    val authorization: MessageAuthorization? = null,
) {
    val cursor: MessageCursor get() = MessageCursor(payload.createdAt, payload.messageId)
}

/**
 * A renderable winning ADD on [target]: one author's reaction, or the pin ([key] `""`), whose [author] is the
 * account whose pin node won.
 */
internal data class MessageMark(
    val target: MessageId,
    val type: DagPayloadType,
    val key: String,
    val author: AccountId,
)

/**
 * Composite cursor for stable pagination of room messages.
 *
 * Display ordering is `(createdAtEpochSeconds, messageId)` (pages read newest first or oldest first) — a total
 * order with no ties, so pagination is stable across live inserts and reloads. The cursor captures
 * a loaded row; the next page begins strictly beyond it.
 */
internal data class MessageCursor(
    val createdAt: Instant,
    val messageId: MessageId,
) : Comparable<MessageCursor> {
    override fun compareTo(other: MessageCursor): Int =
        if (createdAt != other.createdAt) createdAt.compareTo(other.createdAt) else messageId.compareTo(other.messageId)
}

/** The earliest message attaching [fileId]: where the file came from, for the files page. */
internal data class AttachmentOrigin(
    val fileId: FileId,
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val createdAt: Instant,
)

/**
 * What a room holds, for the room list (docs/modules/friends/friends.md §5.1): a `VERIFIED` `Text` or `Call` by the local
 * account ([ownContent]) and by another ([othersContent]); a `VERIFIED` genesis by the local account ([ownStart]); a
 * node this version cannot read ([hasUnsupported]).
 */
internal data class RoomContentFlags(
    val ownContent: Boolean,
    val othersContent: Boolean,
    val ownStart: Boolean,
    val hasUnsupported: Boolean,
) {
    companion object {
        val NONE: RoomContentFlags =
            RoomContentFlags(ownContent = false, othersContent = false, ownStart = false, hasUnsupported = false)
    }
}

/** One `VERIFIED` `RelationSet` of a DM: [author] wrote [value] at [at] (its `createdAt`). */
internal data class DirectRelationWrite(
    val roomId: RoomId,
    val author: AccountId,
    val value: RelationValue,
    val at: Instant,
)

/**
 * Where the held history of a room ends: its [frontier] (`findRoomFrontier`), the [tips], which are the messages no other
 * held one follows, with orphans and unverified ones but without those that can never be shown, and the parents of held
 * messages that are [missing].
 */
internal data class HeldHistory(val frontier: Set<MessageId>, val tips: List<StoredMessage>, val missing: Set<MessageId>)

/** Ids per render check, well below SQLite's limit of bound parameters. */
private const val RENDER_CHECK_BATCH = 500

internal interface MessageRepository {

    /**
     * Insert a message and its parent edges (one row per `payload.prevIds` entry) in one transaction; returns
     * false if a row with the same message_id already exists (dedup). A REACTION or PIN also recomputes its group.
     */
    suspend fun insert(
        payload: DagPayload,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
        verificationState: VerificationState
    ): Boolean

    /** Read-only lookup for the serve gate: messageIds referencing [fileId]. */
    suspend fun findMessageIdsByFileId(fileId: FileId): List<MessageId>

    /**
     * Senders of the messages referencing [fileId], one row per sender, ordered by the sender's
     * earliest message time, then by that sender's smallest message id (a deterministic tie-break;
     * the id need not belong to the earliest message).
     */
    suspend fun findFileSenders(fileId: FileId): List<AccountId>

    /**
     * Attachment metadata of the earliest message referencing [fileId], from the mirrored columns
     * (no payload parsing), or null when no message references it.
     */
    suspend fun findFileAttachment(fileId: FileId): MessageAttachment?

    /** For every attached file, the earliest message referencing it, by `(created_at, message_id)`. */
    suspend fun findFileOrigins(): List<AttachmentOrigin>

    suspend fun findById(messageId: MessageId): StoredMessage?

    /**
     * Chainable frontier (covering antichain): chainable messages that no chainable
     * message references as a parent. Empty if the room is empty or every tip is parked. Over the room without
     * [excluding] and its descendants when that is set.
     */
    suspend fun findRoomFrontier(roomId: RoomId, excluding: MessageId? = null): List<StoredMessage>

    /** Where what is held of [roomId] ends, all three read at one moment. */
    suspend fun findHeldHistory(roomId: RoomId): HeldHistory

    /** [messageId] and every stored message descending from it; empty when [messageId] is not stored. */
    suspend fun findDescendantsOrSelf(messageId: MessageId): Set<MessageId>

    /** Parent IDs of a stored message (empty for the DAG root). */
    suspend fun findParents(messageId: MessageId): List<MessageId>

    /**
     * True when [messageId] is [of] or one of its ancestors over parent edges.
     * Used by the shared visibility rule for removed members.
     */
    suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean

    /**
     * [messageId] and its ancestors over parent edges, without [excluding] and its ancestors (nothing is excluded
     * for null), in no particular order. The nodes a member admitted at [messageId] lacks when it already holds
     * everything up to [excluding].
     */
    suspend fun findAncestorClosure(messageId: MessageId, excluding: MessageId?): List<StoredMessage>

    /** Stored messages in [roomId] referencing [parentId] (used for the ancestry cascade). */
    suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage>

    /**
     * Renderable room page (docs/modules/room events.md §3): the removal-boundary display
     * policy, enforced in SQL — the room's rows the
     * GUI may show (ACTIVE authors; REMOVED authors only inside their removal
     * node's ancestor closure). Hidden rows never leave the DB, so window pages
     * and previews built on this have no holes and the GUI applies no policy.
     */
    suspend fun renderableMessagesInRoom(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor? = null,
    ): List<StoredMessage>

    /**
     * The renderable messages of [roomId]'s main chat strictly after [cursor], oldest first (same render
     * policy as [renderableMessagesInRoom]).
     */
    suspend fun renderableMessagesInRoomAfter(roomId: RoomId, limit: Int, cursor: MessageCursor): List<StoredMessage>

    /** [roomId]'s call log: its renderable `Call` nodes, oldest first (render policy of [renderableMessagesInRoom]). */
    suspend fun renderableCallNodes(roomId: RoomId): List<DagPayload.Call>

    /**
     * One thread's renderable page: the messages posted in the thread started from [threadRoot],
     * with the same order, cursor and render policy as [renderableMessagesInRoom].
     */
    suspend fun renderableThreadMessages(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor? = null,
    ): List<StoredMessage>

    /** The thread's renderable messages strictly after [cursor], oldest first (see [renderableMessagesInRoomAfter]). */
    suspend fun renderableThreadMessagesAfter(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage>

    /**
     * The threads of [roomId] counted over their renderable messages, latest activity first;
     * [threadRoot] narrows it to that one thread.
     */
    suspend fun threadSummaries(roomId: RoomId, threadRoot: MessageId? = null): List<ThreadSummary>

    /**
     * Full-text search (docs/modules/message-storage.md §5) over the renderable messages of all chat rooms, or of
     * [roomId] only: [query] is what the user typed (never FTS syntax; it is cut into prefix-matched terms,
     * all of which must match), results are best match first, then newest. Same render policy as
     * [renderableMessagesInRoom]. Empty for a [query] without a term. [limit] must be in
     * `1..MessageSearchQuery.MAX_LIMIT` (SQLite reads a negative LIMIT as unbounded); only the first
     * `MessageSearchQuery.MAX_TERMS` terms of [query] count.
     */
    suspend fun searchRenderable(
        query: String,
        roomId: RoomId?,
        cursor: MessageCursor?,
        limit: Int,
    ): List<StoredMessage>

    /**
     * Single-message render check for paths that never go through a page query
     * (live window inserts, the incoming-message event). Same predicate as
     * [renderableMessagesInRoom] — a missing row reads as not renderable.
     */
    suspend fun isRenderable(roomId: RoomId, messageId: MessageId): Boolean

    /** Those of [messageIds] that [isRenderable] holds for. */
    suspend fun renderableAmong(roomId: RoomId, messageIds: Collection<MessageId>): Set<MessageId>

    suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage>

    /** The room events [sender] authored in [roomId], in no particular order. */
    suspend fun findRoomEventsBySender(roomId: RoomId, sender: AccountId): List<StoredMessage>

    /**
     * Fold input rows (docs/modules/room events.md §4): `VERIFIED` ∧ `ancestry_complete`,
     * all payload types. Ancestor-closed, so the room fold builds order/closures
     * over exactly these rows.
     */
    suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage>

    /** True if the room holds any message at all (genesis/empty-room checks). */
    suspend fun hasMessages(roomId: RoomId): Boolean

    /** True if the room holds a `VERIFIED` genesis (a `DIRECT` room may hold several, docs/modules/friends/friends.md §3.3). */
    suspend fun hasVerifiedGenesis(roomId: RoomId): Boolean

    suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean)

    /** Mark a stored message's ancestry transitively complete/incomplete (recomputes a mark's group). */
    suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean)

    /**
     * Transition a stored message between verification states (e.g. PENDING -> VERIFIED/REJECTED); a mark's
     * group is recomputed.
     */
    suspend fun updateVerificationState(messageId: MessageId, state: VerificationState)

    /**
     * The winning, renderable ADDs of reactions and pins on [targets] in [roomId], in the order their winning
     * nodes were created. A pin counts only when judged VALID.
     */
    suspend fun marksOf(roomId: RoomId, targets: Collection<MessageId>): List<MessageMark>

    /** The renderable messages of [roomId] that a renderable winning pin ADD points at, oldest pin first. */
    suspend fun pinnedMessages(roomId: RoomId): List<StoredMessage>

    /** Messages waiting on identity state for [deviceId] (used to re-verify once the device is known). */
    suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage>

    /** All messages in the holding-tank state, useful for a boot-time re-verification sweep. */
    suspend fun findAllPending(): List<StoredMessage>

    /** Every UNSUPPORTED message outside GLOBAL (the engine's verdicts), for the boot sweep after an upgrade. */
    suspend fun findAllUnsupportedInRooms(): List<StoredMessage>

    /**
     * The [RoomContentFlags] of every chat room holding a message, or of [roomId] alone, as [local] sees them, in one
     * read. A room absent from the map holds nothing: [RoomContentFlags.NONE].
     */
    suspend fun contentFlags(local: AccountId, roomId: RoomId? = null): Map<RoomId, RoomContentFlags>

    /** Every `VERIFIED` `RelationSet` in [local]'s DMs, or in [roomId] alone, in no order. */
    suspend fun relationWrites(local: AccountId, roomId: RoomId? = null): List<DirectRelationWrite>
}

internal class DefaultMessageRepository(
    database: YapYapDatabase,
    private val dbDispatcher: CoroutineDispatcher = databaseDispatcher,
) : MessageRepository, MessageProjectionStore {
    private val queries = database.messageQueries

    override suspend fun insert(
        payload: DagPayload,
        isOrphaned: Boolean,
        ancestryComplete: Boolean,
        verificationState: VerificationState,
    ): Boolean = withContext(dbDispatcher) {
        val projection = MessageProjection.of(payload)
        queries.transactionWithResult {
            val inserted = queries.selectMessageById(payload.messageId).executeAsOneOrNull() == null
            if (inserted) {
                queries.insertMessage(
                    message_id = payload.messageId,
                    room_id = payload.roomId,
                    sender_account_id = payload.senderAccountId,
                    author_device_id = payload.authorDeviceId,
                    verification_state = verificationState,
                    created_at_epoch_seconds = payload.createdAt,
                    payload_type = payload.payloadType,
                    message_payload = payload.encode(),
                    is_orphaned = isOrphaned,
                    ancestry_complete = ancestryComplete,
                    reply_to = projection.replyTo,
                    thread_root = projection.threadRoot,
                    thread_name = projection.threadName,
                    decode_state = projection.decodeState,
                    projection_version = CURRENT_PROJECTION_VERSION.toLong(),
                    body_text = projection.bodyText,
                    mark_target = projection.markTarget,
                    mark_key = projection.markKey,
                )
                payload.prevIds.forEach { queries.insertMessageParent(message_id = payload.messageId, parent_id = it) }
                recomputeMarkGroupOf(payload.messageId)
                insertAttachmentRows(payload.messageId, projection.attachments)
                insertSearchRow(payload.messageId, projection)
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.MESSAGE_INSERTED,
                    message = "Inserted message into room",
                    fields = mapOf(
                        "messageId" to payload.messageId,
                        "roomId" to payload.roomId,
                        "isOrphaned" to isOrphaned,
                        "ancestryComplete" to ancestryComplete,
                    ),
                )
            } else {
                AppLog.warn(
                    component = LogComponent.DATABASE,
                    event = LogEvent.MESSAGE_INSERT_DUPLICATE,
                    message = "Message insert skipped — message_id already present",
                    fields = mapOf(
                        "messageId" to payload.messageId,
                        "roomId" to payload.roomId,
                    ),
                )
            }
            inserted
        }
    }

    override suspend fun findMessageIdsByFileId(fileId: FileId): List<MessageId> =
        withContext(dbDispatcher) {
            queries.selectMessageIdsByFileId(fileId).executeAsList()
        }

    override suspend fun findFileSenders(fileId: FileId): List<AccountId> =
        withContext(dbDispatcher) {
            queries.selectFileSenders(fileId).executeAsList()
        }

    override suspend fun findFileAttachment(fileId: FileId): MessageAttachment? =
        withContext(dbDispatcher) {
            queries.selectFileAttachment(fileId).executeAsOneOrNull()?.let { row ->
                MessageAttachment(
                    fileId = row.file_id,
                    fileName = row.file_name,
                    mimeType = row.mime_type,
                    totalBytes = row.total_bytes,
                )
            }
        }

    override suspend fun findFileOrigins(): List<AttachmentOrigin> =
        withContext(dbDispatcher) {
            queries.selectFileOrigins().executeAsList().map { row ->
                AttachmentOrigin(
                    fileId = row.file_id,
                    messageId = row.message_id,
                    roomId = row.room_id,
                    senderAccountId = row.sender_account_id,
                    createdAt = row.created_at_epoch_seconds,
                )
            }
        }

    override suspend fun findStaleProjections(after: MessageId?, limit: Int): List<StaleProjection> =
        withContext(dbDispatcher) {
            queries.selectStaleProjections(
                currentVersion = CURRENT_PROJECTION_VERSION.toLong(),
                after = after,
                limit = limit.toLong(),
            ).executeAsList().map { StaleProjection(it.message_id, it.message_payload) }
        }

    override suspend fun rewriteProjections(payloads: List<DagPayload>) {
        withContext(dbDispatcher) {
            queries.transaction {
                queries.deleteMessageFts(payloads.map { MessageIdAdapter.encode(it.messageId) })
                for (payload in payloads) {
                    val projection = MessageProjection.of(payload)
                    queries.updateProjection(
                        payload_type = payload.payloadType,
                        decode_state = projection.decodeState,
                        projection_version = CURRENT_PROJECTION_VERSION.toLong(),
                        body_text = projection.bodyText,
                        reply_to = projection.replyTo,
                        thread_root = projection.threadRoot,
                        thread_name = projection.threadName,
                        mark_target = projection.markTarget,
                        mark_key = projection.markKey,
                        message_id = payload.messageId,
                    )
                    queries.deleteMessageAttachments(payload.messageId)
                    insertAttachmentRows(payload.messageId, projection.attachments)
                    insertSearchRow(payload.messageId, projection)
                }
            }
        }
    }

    private fun insertSearchRow(messageId: MessageId, projection: MessageProjection) {
        val document = projection.searchDocument ?: return
        queries.insertMessageFts(
            message_id = MessageIdAdapter.encode(messageId),
            body = document.body,
            thread_name = document.threadName,
            file_names = document.fileNames,
        )
    }

    private fun insertAttachmentRows(
        messageId: MessageId,
        attachments: List<MessageAttachment>,
    ) {
        attachments.forEach { attachment ->
            queries.insertMessageAttachment(
                message_id = messageId,
                file_id = attachment.fileId,
                file_name = attachment.fileName,
                mime_type = attachment.mimeType,
                total_bytes = attachment.totalBytes,
            )
        }
    }

    override suspend fun findById(messageId: MessageId): StoredMessage? =
        withContext(dbDispatcher) {
            val row = queries.selectMessageById(messageId).executeAsOneOrNull()?.toRow()
            if (row == null) {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.MESSAGE_FETCH_MISS,
                    message = "Message not found by id",
                    fields = mapOf("messageId" to messageId),
                )
            } else {
                AppLog.debug(
                    component = LogComponent.DATABASE,
                    event = LogEvent.MESSAGE_FETCHED,
                    message = "Message found by id",
                    fields = mapOf(
                        "messageId" to messageId,
                        "roomId" to row.payload.roomId,
                        "isOrphaned" to row.isOrphaned,
                    ),
                )
            }
            row
        }

    override suspend fun findRoomFrontier(roomId: RoomId, excluding: MessageId?): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectRoomFrontier(excluding, roomId).executeAsList().map { it.toRow() }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_FETCHED,
                message = "Room frontier fetched",
                fields = mapOf(
                    "roomId" to roomId,
                    "tipCount" to rows.size,
                ),
            )
            rows
        }

    override suspend fun findHeldHistory(roomId: RoomId): HeldHistory =
        withContext(dbDispatcher) {
            queries.transactionWithResult {
                HeldHistory(
                    frontier = queries.selectRoomFrontier(null, roomId).executeAsList().map { it.message_id }.toSet(),
                    tips = queries.selectHeldTips(roomId).executeAsList().map { it.toRow() },
                    missing = queries.selectMissingParents(roomId).executeAsList().toSet(),
                )
            }
        }

    override suspend fun findDescendantsOrSelf(messageId: MessageId): Set<MessageId> =
        withContext(dbDispatcher) {
            queries.selectDescendantsOrSelf(messageId).executeAsList().toSet()
        }

    override suspend fun findParents(messageId: MessageId): List<MessageId> =
        withContext(dbDispatcher) {
            queries.selectParentsByMessage(messageId).executeAsList()
        }

    override suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean =
        messageId == of || withContext(dbDispatcher) {
            queries.isAncestorOrSelf(of, messageId).executeAsOne()
        }

    override suspend fun findAncestorClosure(messageId: MessageId, excluding: MessageId?): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectAncestorClosure(messageId, excluding).executeAsList().map { it.toRow() }
        }

    override suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectChildrenInRoom(parentId, roomId).executeAsList().map { it.toRow() }
        }

    override suspend fun findRoomEventsBySender(roomId: RoomId, sender: AccountId): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectRoomEventsBySender(roomId, sender).executeAsList().map { it.toRow() }
        }

    override suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectAllMessagesInRoom(roomId).executeAsList().map { it.toRow() }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ROOM_QUERIED,
                message = "Fetched all messages in room",
                fields = mapOf(
                    "roomId" to roomId,
                    "resultCount" to rows.size,
                ),
            )
            rows
        }

    override suspend fun renderableMessagesInRoom(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectRenderablePageDesc(
                roomId = roomId,
                cursorCreated = cursor?.createdAt,
                cursorMessageId = cursor?.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ROOM_QUERIED,
                message = "Fetched renderable message page from room",
                fields = mapOf(
                    "roomId" to roomId,
                    "limit" to limit,
                    "resultCount" to rows.size,
                ),
            )
            rows
        }

    override suspend fun renderableMessagesInRoomAfter(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectRenderablePageAsc(
                roomId = roomId,
                cursorCreated = cursor.createdAt,
                cursorMessageId = cursor.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
        }

    override suspend fun renderableCallNodes(roomId: RoomId): List<DagPayload.Call> =
        withContext(dbDispatcher) {
            queries.selectRenderableCallNodes(roomId = roomId).executeAsList()
                .mapNotNull { it.toRow().payload as? DagPayload.Call }
        }

    override suspend fun renderableThreadMessagesAfter(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor,
    ): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectRenderableThreadPageAsc(
                roomId = roomId,
                threadRoot = threadRoot,
                cursorCreated = cursor.createdAt,
                cursorMessageId = cursor.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
        }

    override suspend fun renderableThreadMessages(
        roomId: RoomId,
        threadRoot: MessageId,
        limit: Int,
        cursor: MessageCursor?,
    ): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectRenderableThreadPageDesc(
                roomId = roomId,
                threadRoot = threadRoot,
                cursorCreated = cursor?.createdAt,
                cursorMessageId = cursor?.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
        }

    override suspend fun threadSummaries(roomId: RoomId, threadRoot: MessageId?): List<ThreadSummary> =
        withContext(dbDispatcher) {
            queries.selectThreadSummaries(roomId = roomId, threadRoot = threadRoot).executeAsList().mapNotNull { row ->
                val root = row.thread_root
                val last = row.last_activity ?: return@mapNotNull null
                ThreadSummary(
                    rootId = root,
                    name = row.thread_name,
                    replyCount = row.reply_count.toInt(),
                    lastActivity = last,
                )
            }
        }

    override suspend fun searchRenderable(
        query: String,
        roomId: RoomId?,
        cursor: MessageCursor?,
        limit: Int,
    ): List<StoredMessage> {
        require(limit in 1..MessageSearchQuery.MAX_LIMIT) { "limit must be in 1..${MessageSearchQuery.MAX_LIMIT}" }
        val match = MessageSearchQuery.matchOf(query) ?: return emptyList()
        return withContext(dbDispatcher) {
            queries.searchRenderable(
                roomId = roomId,
                match = match,
                cursorCreated = cursor?.createdAt,
                cursorMessageId = cursor?.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
        }
    }

    override suspend fun isRenderable(roomId: RoomId, messageId: MessageId): Boolean =
        messageId in renderableAmong(roomId, listOf(messageId))

    override suspend fun renderableAmong(roomId: RoomId, messageIds: Collection<MessageId>): Set<MessageId> =
        withContext(dbDispatcher) {
            messageIds.chunked(RENDER_CHECK_BATCH)
                .flatMapTo(mutableSetOf()) { queries.selectRenderableAmong(roomId, it).executeAsList() }
        }

    override suspend fun hasMessages(roomId: RoomId): Boolean =
        withContext(dbDispatcher) {
            queries.selectHasMessagesInRoom(roomId).executeAsOne()
        }

    override suspend fun hasVerifiedGenesis(roomId: RoomId): Boolean =
        withContext(dbDispatcher) {
            queries.selectHasVerifiedGenesisInRoom(roomId).executeAsOne()
        }

    override suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectFoldableInRoom(roomId).executeAsList().map { it.toRow() }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ROOM_QUERIED,
                message = "Fetched fold input rows in room",
                fields = mapOf(
                    "roomId" to roomId,
                    "resultCount" to rows.size,
                ),
            )
            rows
        }

    override suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean) {
        withContext(dbDispatcher) {
            queries.updateMessageOrphanedFlag(isOrphaned, messageId)
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ORPHAN_FLAG_UPDATED,
                message = "Updated message orphaned flag",
                fields = mapOf(
                    "messageId" to messageId,
                    "isOrphaned" to isOrphaned,
                ),
            )
        }
    }

    override suspend fun updateVerificationState(messageId: MessageId, state: VerificationState) {
        withContext(dbDispatcher) {
            queries.transaction {
                queries.updateMessageVerificationState(state, messageId)
                recomputeMarkGroupOf(messageId)
            }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_VERIFICATION_STATE_UPDATED,
                message = "Updated message verification state",
                fields = mapOf(
                    "messageId" to messageId,
                    "verificationState" to state,
                ),
            )
        }
    }

    override suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectPendingByAuthor(deviceId).executeAsList().map { it.toRow() }
        }

    override suspend fun findAllPending(): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectAllPending().executeAsList().map { it.toRow() }
        }

    override suspend fun findAllUnsupportedInRooms(): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectAllUnsupportedInRooms(RoomId.GLOBAL).executeAsList().map { it.toRow() }
        }

    override suspend fun contentFlags(local: AccountId, roomId: RoomId?): Map<RoomId, RoomContentFlags> =
        withContext(dbDispatcher) {
            queries.selectRoomContentFlags(local, RoomId.GLOBAL, roomId).executeAsList().associate { row ->
                row.room_id to RoomContentFlags(
                    ownContent = row.own_content,
                    othersContent = row.others_content,
                    ownStart = row.own_start,
                    hasUnsupported = row.has_unsupported,
                )
            }
        }

    override suspend fun relationWrites(local: AccountId, roomId: RoomId?): List<DirectRelationWrite> =
        withContext(dbDispatcher) {
            queries.selectDirectRoomEvents(local, roomId).executeAsList().mapNotNull { row ->
                val payload = DagPayload.decode(row.message_payload) as? DagPayload.RoomEvent ?: return@mapNotNull null
                val event = payload.decodeEvent() as? RoomEventPayload.RelationSet ?: return@mapNotNull null
                DirectRelationWrite(row.room_id, payload.senderAccountId, event.value, payload.createdAt)
            }
        }

    override suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean) {
        withContext(dbDispatcher) {
            queries.transaction {
                queries.updateMessageAncestryComplete(complete, messageId)
                recomputeMarkGroupOf(messageId)
            }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ORPHAN_FLAG_UPDATED,
                message = "Updated message ancestry-complete flag",
                fields = mapOf(
                    "messageId" to messageId,
                    "ancestryComplete" to complete,
                ),
            )
        }
    }

    /**
     * The room fold's pin verdicts: sets [value] on exactly the given rows, then recomputes their reaction/pin
     * groups. Callers pass only the rows whose value changed. Runs on the calling database thread, joining the
     * caller's transaction.
     */
    fun updateAuthorizationNow(messageIds: Collection<MessageId>, value: MessageAuthorization) {
        if (messageIds.isEmpty()) return
        queries.transaction {
            queries.updateMessageAuthorization(value, messageIds)
            messageIds.forEach { recomputeMarkGroupOf(it) }
        }
    }

    override suspend fun marksOf(roomId: RoomId, targets: Collection<MessageId>): List<MessageMark> {
        if (targets.isEmpty()) return emptyList()
        return withContext(dbDispatcher) {
            queries.selectMarksForTargets(roomId, targets).executeAsList().map { row ->
                MessageMark(row.target_id, row.payload_type, row.mark_key, row.author_account_id)
            }
        }
    }

    override suspend fun pinnedMessages(roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectPinned(roomId).executeAsList().map { it.toRow() }
        }

    override suspend fun rebuildMarks() {
        withContext(dbDispatcher) {
            queries.transaction {
                queries.deleteAllMessageReactions()
                queries.selectAllMarkGroupKeys().executeAsList()
                    .mapNotNull {
                        markGroupOf(
                            it.room_id,
                            it.sender_account_id,
                            it.payload_type,
                            it.mark_target,
                            it.mark_key
                        )
                    }
                    .distinct()
                    .forEach { recomputeMarkGroup(it) }
            }
        }
    }

    private fun recomputeMarkGroupOf(messageId: MessageId) {
        val key = queries.selectMarkGroupKey(messageId).executeAsOneOrNull() ?: return
        markGroupOf(key.room_id, key.sender_account_id, key.payload_type, key.mark_target, key.mark_key)
            ?.let { recomputeMarkGroup(it) }
    }

    /**
     * Re-derives one group's winner (docs/modules/spaces/spaces.md I21): among the group's nodes that are no strict
     * ancestor of another, the highest [MessageId]. The whole group is read every time because an incremental
     * compare could take an orphan for concurrent.
     */
    private fun recomputeMarkGroup(group: MarkGroup) {
        queries.deleteMessageReaction(group.roomId, group.target, group.type, group.key, group.author)
        val winner = queries.selectMarkGroupWinner(group.roomId, group.author, group.type, group.target, group.key)
            .executeAsOneOrNull() ?: return
        queries.upsertMessageReaction(
            room_id = group.roomId,
            target_id = group.target,
            payload_type = group.type,
            mark_key = group.key,
            author_account_id = winner.sender_account_id,
            winner_node_id = winner.message_id,
            op = markOpOf(DagPayload.decode(winner.message_payload)),
        )
    }

    private fun markOpOf(payload: DagPayload): MarkOp =
        checkNotNull((payload as? DagPayload.Reaction)?.op ?: (payload as? DagPayload.Pin)?.op) {
            "a mark group row decoded to ${payload.payloadType}"
        }

    private fun Messages.toRow(): StoredMessage {
        val payload = runCatching { DagPayload.decode(this.message_payload) }.getOrElse { error ->
            AppLog.error(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_DECODE_FAILED,
                message = "Failed to decode stored message payload",
                throwable = error,
                fields = mapOf(
                    "messageId" to this.message_id,
                    "roomId" to this.room_id,
                    "payloadType" to this.payload_type,
                ),
            )
            throw error
        }
        return StoredMessage(
            payload = payload,
            isOrphaned = this.is_orphaned,
            verificationState = this.verification_state,
            ancestryComplete = this.ancestry_complete,
            authorization = this.authorization,
        )
    }
}

/** One I21 convergence group: a REACTION group is one [author]'s; a PIN group (null [author]) spans every author. */
private data class MarkGroup(
    val roomId: RoomId,
    val author: AccountId?,
    val type: DagPayloadType,
    val target: MessageId,
    val key: String,
)

private fun markGroupOf(
    roomId: RoomId,
    sender: AccountId,
    type: DagPayloadType,
    target: MessageId?,
    key: String?,
): MarkGroup? {
    if (target == null || key == null) return null
    val author = if (type == DagPayloadType.PIN) null else sender
    return MarkGroup(roomId, author, type, target, key)
}
