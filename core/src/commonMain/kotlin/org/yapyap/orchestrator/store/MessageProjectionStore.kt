package org.yapyap.orchestrator.store

import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload

/** A stored row projected below [CURRENT_PROJECTION_VERSION]: its id and the bytes to project again. */
internal class StaleProjection(
    val messageId: MessageId,
    val payloadBytes: ByteArray,
)

/**
 * The reprojector's view of the message store (docs/modules/message-storage.md §4): scan the rows projected below
 * [CURRENT_PROJECTION_VERSION] and rewrite their projection. [DefaultMessageRepository] implements it,
 * so the projected columns are written in one owner, and only from [MessageProjection].
 */
internal interface MessageProjectionStore {

    /** The next [limit] stale rows with a message id above [after] (from the start when null), by message id. */
    suspend fun findStaleProjections(after: MessageId?, limit: Int): List<StaleProjection>

    /**
     * Rewrites the projected columns, attachment rows and search row of each payload's message from
     * [MessageProjection.of] and marks it [CURRENT_PROJECTION_VERSION], in one transaction.
     */
    suspend fun rewriteProjections(payloads: List<DagPayload>)

    /**
     * Recomputes `message_reactions` from scratch in one transaction: every row deleted, then every
     * reaction/pin group's winner derived again from `messages`.
     */
    suspend fun rebuildMarks()
}
