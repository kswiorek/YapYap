package org.yapyap.orchestrator.store

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload

/**
 * Brings every row projected below [CURRENT_PROJECTION_VERSION] up to date (docs/modules/message-storage.md §4):
 * re-decodes its stored bytes and rewrites its projection, in batches of [BATCH_SIZE] rows (one transaction
 * per batch), in the background. Rows it has not reached keep their old projection.
 *
 * A row whose bytes do not decode is left as it is (store-don't-drop) and counted: one summary log per run
 * gives the count and the first few ids. It stays below the current version, so the scan pages by message id
 * and moves past it instead of asking for it again; a batch with nothing to rewrite opens no transaction.
 * A run that rewrote any row then rebuilds the reaction/pin winners ([MessageProjectionStore.rebuildMarks]),
 * the backstop for groups whose projected target or key were not known before.
 */
internal class MessageReprojector(
    private val store: MessageProjectionStore,
) {
    /** Starts the scan in [scope]; the job ends when every stale row has been visited. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        try {
            run()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.MESSAGE_REPROJECTION_FAILED,
                message = "Message reprojection failed; unfinished rows are retried at the next start",
                fields = mapOf("error" to e.toString()),
            )
        }
    }

    /** One full scan; returns the number of rows rewritten. */
    internal suspend fun run(): Int {
        var after: MessageId? = null
        var rewritten = 0
        var skipped = 0
        val skippedSample = ArrayList<MessageId>(SKIPPED_SAMPLE_SIZE)
        while (true) {
            val page = store.findStaleProjections(after, BATCH_SIZE)
            if (page.isEmpty()) break
            val decoded = page.mapNotNull { row ->
                decodeOrNull(row).also {
                    if (it == null) {
                        skipped++
                        if (skippedSample.size < SKIPPED_SAMPLE_SIZE) skippedSample += row.messageId
                    }
                }
            }
            if (decoded.isNotEmpty()) store.rewriteProjections(decoded)
            rewritten += decoded.size
            after = page.last().messageId
        }
        if (rewritten > 0) store.rebuildMarks()
        if (skipped > 0) {
            AppLog.warn(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.MESSAGE_REPROJECTION_SKIPPED,
                message = "Stored messages do not decode; their projections are left as they are",
                fields = mapOf("rows" to skipped, "firstMessageIds" to skippedSample),
            )
        }
        if (rewritten > 0) {
            AppLog.info(
                component = LogComponent.ORCHESTRATOR,
                event = LogEvent.MESSAGE_REPROJECTED,
                message = "Reprojected stored messages",
                fields = mapOf("rows" to rewritten),
            )
        }
        return rewritten
    }

    private fun decodeOrNull(row: StaleProjection): DagPayload? =
        try {
            DagPayload.decode(row.payloadBytes)
        } catch (_: Exception) {
            null
        }

    internal companion object {
        /** Rows re-decoded and rewritten per transaction. */
        const val BATCH_SIZE: Int = 200

        /** Undecodable rows named in the one summary log of a run. */
        const val SKIPPED_SAMPLE_SIZE: Int = 5
    }
}
