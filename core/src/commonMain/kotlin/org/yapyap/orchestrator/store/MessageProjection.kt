package org.yapyap.orchestrator.store

import org.yapyap.orchestrator.dag.DecodeState
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.GlobalEventPayload
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.envelopes.RoomEventPayload

/**
 * The version of [MessageProjection]. Bump it whenever the projection changes (a new projected column, a
 * decoder fix, a body decoder that can read rows previously unreadable): [MessageReprojector] then rewrites
 * every row projected below it (docs/modules/message-storage.md §4). The reprojection also rewrites `payload_type`, so a
 * node stored with the local-only UNSUPPORTED type gets its real type once this version can read it.
 */
internal const val CURRENT_PROJECTION_VERSION: Int = 3

/**
 * The text of one `message_fts` row (docs/modules/message-storage.md §5), already [MessageSearchQuery.fold]ed;
 * [fileNames] are the attachments' names joined by spaces.
 */
internal data class SearchDocument(
    val body: String,
    val threadName: String?,
    val fileNames: String,
)

/**
 * Everything a `messages` row (and its `message_attachments` and `message_fts` rows) mirrors from its [DagPayload]: the one
 * place these values are computed, for insert and reprojection alike, so a row is never projected two ways.
 * The payload bytes stay the truth; this is a rebuildable cache.
 */
internal data class MessageProjection(
    val decodeState: DecodeState,
    /** A text node's text; null for events and unreadable nodes. */
    val bodyText: String?,
    val replyTo: MessageId?,
    val threadRoot: MessageId?,
    val threadName: String?,
    val attachments: List<MessageAttachment>,
    /** A reaction's or pin's target, mirrored for the marks projection; null for every other node. */
    val markTarget: MessageId?,
    /** A reaction's key, mirrored for the marks projection; `""` for a pin; null for every other node. */
    val markKey: String?,
) {
    /** The message's search row; null for nodes that are not searchable text (events, unreadable nodes). */
    val searchDocument: SearchDocument? =
        bodyText?.let { body ->
            SearchDocument(
                body = MessageSearchQuery.fold(body),
                threadName = threadName?.let(MessageSearchQuery::fold),
                fileNames = MessageSearchQuery.fold(attachments.joinToString(" ") { it.fileName }),
            )
        }

    companion object {
        fun of(payload: DagPayload): MessageProjection = when (payload) {
            is DagPayload.Text -> MessageProjection(
                decodeState = DecodeState.DECODED,
                bodyText = payload.text,
                replyTo = payload.replyTo,
                threadRoot = payload.threadRoot,
                threadName = payload.threadName,
                attachments = payload.attachments,
                markTarget = null,
                markKey = null,
            )

            is DagPayload.Opaque -> withoutBody(DecodeState.UNREADABLE)

            // An event of an unknown kind is unreadable; a known kind that fails to decode is REJECTED, not unreadable.
            is DagPayload.GlobalEvent -> withoutBody(
                if (runCatching { payload.decodeEvent() }.getOrNull() is GlobalEventPayload.Unknown) {
                    DecodeState.UNREADABLE
                } else {
                    DecodeState.DECODED
                },
            )

            is DagPayload.RoomEvent -> withoutBody(
                if (runCatching { payload.decodeEvent() }.getOrNull() is RoomEventPayload.Unknown) {
                    DecodeState.UNREADABLE
                } else {
                    DecodeState.DECODED
                },
            )

            is DagPayload.Call -> withoutBody(DecodeState.DECODED)

            is DagPayload.Reaction -> withoutBody(DecodeState.DECODED).copy(
                markTarget = payload.target,
                markKey = payload.key
            )

            is DagPayload.Pin -> withoutBody(DecodeState.DECODED).copy(markTarget = payload.target, markKey = "")
        }

        private fun withoutBody(decodeState: DecodeState) = MessageProjection(
            decodeState = decodeState,
            bodyText = null,
            replyTo = null,
            threadRoot = null,
            threadName = null,
            attachments = emptyList(),
            markTarget = null,
            markKey = null,
        )
    }
}
