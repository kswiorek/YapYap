package org.yapyap.orchestrator.file

import org.yapyap.protocol.FileId

/** The user's say over downloading a file, owned by the pull coordinator (the only writer of its pull rows). */
internal interface FileUserControl {
    /** Download [fileId] now: a declined or failed receive is reopened and the pull starts at once. No-op when READY. */
    suspend fun downloadFile(fileId: FileId)

    /** Never download [fileId] again unless the user downloads it later: a live pull is aborted and the receive goes DECLINED. */
    suspend fun cancelDownload(fileId: FileId)
}
