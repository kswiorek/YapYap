package org.yapyap.orchestrator.file

import org.yapyap.protocol.FileId

/** The user's say over a file, owned by the pull coordinator (the only writer of its pull rows). */
internal interface FileUserControl {
    /**
     * Download [fileId] now: a DECLINED, NO_SPACE or FAILED receive or a DELETED descriptor is
     * cleared, the pull row is created and the pull starts at once. No-op when the file is held
     * (its bytes still readable) or already being received (IN_FLIGHT or STALLED).
     */
    suspend fun downloadFile(fileId: FileId)

    /**
     * Never download [fileId] unless downloaded later: a live pull is aborted, the pull row drops,
     * and a receive in progress goes DECLINED. Nothing goes on the wire.
     */
    suspend fun cancelDownload(fileId: FileId)

    /**
     * Delete [fileId]: block every later fetch with a DELETED descriptor, cancel its live transfers
     * and drop its receive row. A no-op when no descriptor exists; `cancelDownload` covers a file
     * being received.
     */
    suspend fun deleteFile(fileId: FileId)
}
