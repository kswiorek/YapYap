package org.yapyap.orchestrator.file

import org.yapyap.protocol.FileId
import kotlin.time.Instant

/**
 * The changes to a receive anyone but the receive engine may ask for. The engine is the only writer of
 * `file_receives`; each verb is a guarded transition under its lock, so a verb never overwrites a state
 * it did not expect (a stall never overwrites READY).
 */
internal interface FileReceiveControl {
    /**
     * The gap trigger (design §8): [fileId] goes STALLED if it is still IN_FLIGHT.
     * The coordinator tracks the last P advance per file on a monotonic clock (time while
     * this device runs) and decides staleness; the engine re-checks IN_FLIGHT under its
     * lock, so a completion meanwhile wins. False when it completed or ended meanwhile.
     */
    suspend fun markStalled(fileId: FileId, now: Instant): Boolean

    /**
     * The user cancelled [fileId]'s download: a receive not yet READY goes DECLINED, its `.part`
     * and staged rows drop, and the transfer authors are answered. No-op when there is no receive
     * row (nothing was fetched yet) or it is READY.
     */
    suspend fun decline(fileId: FileId, now: Instant)

    /**
     * The user downloaded [fileId]: a DECLINED or FAILED receive is cleared so the next OFFER or
     * PULL_OK starts it afresh. False when the file is already READY or being received (IN_FLIGHT
     * or STALLED); downloadFile is then a no-op.
     */
    suspend fun reopen(fileId: FileId): Boolean

    /**
     * Marks [fileId] DELETED under its file lock (the store deletes a COPY's bytes). The lock
     * serializes this with a concurrent completion, so adoption can never un-delete the file.
     */
    suspend fun markFileDeleted(fileId: FileId)

    /** Drops [fileId]'s receive row, `.part` and staged rows, whatever its status. */
    suspend fun deleteReceived(fileId: FileId)
}
