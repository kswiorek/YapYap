package org.yapyap.orchestrator.store

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.persistence.MessageIdAdapter
import org.yapyap.persistence.Messages
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.databaseDispatcher
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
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
)

/** The earliest message attaching [fileId]: where the file came from, for the files page. */
internal data class AttachmentOrigin(
    val fileId: FileId,
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val createdAt: Instant,
)

internal interface MessageRepository {

    /** Insert a message; returns false if a row with the same message_id already exists (dedup). */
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
    suspend fun findFileAttachment(fileId: FileId): DagPayload.Attachment?

    /** For every attached file, the earliest message referencing it, by `(created_at, message_id)`. */
    suspend fun findFileOrigins(): List<AttachmentOrigin>

    suspend fun findById(messageId: MessageId): StoredMessage?

    /**
     * Chainable frontier (covering antichain): chainable messages that no chainable
     * message references as a parent. Empty if the room is empty or every tip is parked.
     */
    suspend fun findRoomFrontier(roomId: RoomId): List<StoredMessage>

    /** Parent IDs of a stored message (empty for the DAG root). */
    suspend fun findParents(messageId: MessageId): List<MessageId>

    /**
     * True when [messageId] is [of] or one of its ancestors over parent edges.
     * Used by the shared visibility rule for removed members.
     */
    suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean

    suspend fun insertParent(messageId: MessageId, parentId: MessageId)

    /** Stored messages in [roomId] referencing [parentId] (used for the ancestry cascade). */
    suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage>

    suspend fun findMessagesInRoomPageDesc(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?
    ): List<StoredMessage>

    /**
     * Renderable room page (docs/room events.md §3): the removal-boundary display
     * policy, enforced in SQL — `findMessagesInRoomPageDesc` filtered to rows the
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
     * Full-text search (docs/message-storage.md §5) over the renderable messages of all chat rooms, or of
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

    suspend fun findAllInRoom(roomId: RoomId): List<StoredMessage>

    /**
     * Fold input rows (docs/room events.md §4): `VERIFIED` ∧ `ancestry_complete`,
     * all payload types. Ancestor-closed, so the room fold builds order/closures
     * over exactly these rows.
     */
    suspend fun findFoldableInRoom(roomId: RoomId): List<StoredMessage>

    /** True if the room holds any message at all (genesis/empty-room checks). */
    suspend fun hasMessages(roomId: RoomId): Boolean

    suspend fun updateOrphanedFlag(messageId: MessageId, isOrphaned: Boolean)

    /** Mark a stored message's ancestry transitively complete/incomplete. */
    suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean)

    /** Transition a stored message between verification states (e.g. PENDING -> VERIFIED/REJECTED). */
    suspend fun updateVerificationState(messageId: MessageId, state: VerificationState)

    /** Messages waiting on identity state for [deviceId] (used to re-verify once the device is known). */
    suspend fun findPendingByAuthor(deviceId: PeerId): List<StoredMessage>

    /** All messages in the holding-tank state, useful for a boot-time re-verification sweep. */
    suspend fun findAllPending(): List<StoredMessage>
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
            )
            val inserted = queries.selectMessageById(payload.messageId).executeAsOneOrNull() != null
            if (inserted) {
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

    override suspend fun findFileAttachment(fileId: FileId): DagPayload.Attachment? =
        withContext(dbDispatcher) {
            queries.selectFileAttachment(fileId).executeAsOneOrNull()?.let { row ->
                DagPayload.Attachment(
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
                        decode_state = projection.decodeState,
                        projection_version = CURRENT_PROJECTION_VERSION.toLong(),
                        body_text = projection.bodyText,
                        reply_to = projection.replyTo,
                        thread_root = projection.threadRoot,
                        thread_name = projection.threadName,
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
        attachments: List<DagPayload.Attachment>,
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

    override suspend fun findRoomFrontier(roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectRoomFrontier(roomId).executeAsList().map { it.toRow() }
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

    override suspend fun findParents(messageId: MessageId): List<MessageId> =
        withContext(dbDispatcher) {
            queries.selectParentsByMessage(messageId).executeAsList()
        }

    override suspend fun isAncestorOrSelf(messageId: MessageId, of: MessageId): Boolean {
        if (messageId == of) return true
        return withContext(dbDispatcher) {
            queries.isAncestorOrSelf(of, messageId).executeAsOne()
        }
    }

    override suspend fun insertParent(messageId: MessageId, parentId: MessageId) {
        withContext(dbDispatcher) {
            queries.insertMessageParent(message_id = messageId, parent_id = parentId)
        }
    }

    override suspend fun findChildrenInRoom(parentId: MessageId, roomId: RoomId): List<StoredMessage> =
        withContext(dbDispatcher) {
            queries.selectChildrenInRoom(parentId, roomId).executeAsList().map { it.toRow() }
        }

    override suspend fun findMessagesInRoomPageDesc(
        roomId: RoomId,
        limit: Int,
        cursor: MessageCursor?
    ): List<StoredMessage> =
        withContext(dbDispatcher) {
            val rows = queries.selectMessagesInRoomPageDesc(
                roomId = roomId,
                cursorCreated = cursor?.createdAt,
                cursorMessageId = cursor?.messageId,
                limit = limit.toLong(),
            ).executeAsList().map { it.toRow() }
            AppLog.debug(
                component = LogComponent.DATABASE,
                event = LogEvent.MESSAGE_ROOM_QUERIED,
                message = "Fetched message page from room",
                fields = mapOf(
                    "roomId" to roomId,
                    "limit" to limit,
                    "resultCount" to rows.size,
                ),
            )
            rows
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
                val root = row.thread_root ?: return@mapNotNull null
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
        withContext(dbDispatcher) {
            queries.selectIsRenderable(roomId, messageId).executeAsOne()
        }

    override suspend fun hasMessages(roomId: RoomId): Boolean =
        withContext(dbDispatcher) {
            queries.selectHasMessagesInRoom(roomId).executeAsOne()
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
            queries.updateMessageVerificationState(state, messageId)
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

    override suspend fun updateAncestryComplete(messageId: MessageId, complete: Boolean) {
        withContext(dbDispatcher) {
            queries.updateMessageAncestryComplete(complete, messageId)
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
        )
    }
}
