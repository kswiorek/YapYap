package org.yapyap.orchestrator.file

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.yapyap.protocol.FileId

/**
 * Files a send is still preparing or appending (design §10): pinned from import until the message
 * reaches the DAG or the send gives up. Private to [OutgoingAttachments]; only the last unpin may
 * delete the descriptor when no message references it, so two concurrent sends of the same file
 * never pull it from under each other. Counts are per file, in memory: a restart has no sends in
 * flight.
 */
internal class FilePins {
    // One mutex for all files; onLast does a DB read and a file delete under it, so keep work short.
    private val mutex = Mutex()
    private val counts = mutableMapOf<FileId, Int>()

    suspend fun pin(fileId: FileId) = mutex.withLock {
        counts[fileId] = (counts[fileId] ?: 0) + 1
    }

    /**
     * Drops one pin of [fileId]. When it was the last, [onLast] runs while still holding the pin
     * lock, so no other send can pin the file between the check and what [onLast] deletes.
     */
    suspend fun unpin(fileId: FileId, onLast: suspend () -> Unit = {}) = mutex.withLock {
        val left = (counts[fileId] ?: return@withLock) - 1
        if (left > 0) {
            counts[fileId] = left
        } else {
            counts.remove(fileId)
            onLast()
        }
    }
}
