package org.yapyap.orchestrator.runtime.file

import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.protocol.FileId

/**
 * GUI-facing receive state for one file: the receive engine's durable state, vended for
 * display (progress bars, "preparing" placeholders). What is *stored* (paths, content URIs,
 * bytes) only ever leaves through [FileTransferService.localFile].
 */
public data class FileReceiveSnapshot(
    val fileId: FileId,
    val status: FileReceiveStatus,
    val contiguousBytes: Long,
    val totalBytes: Long,
)

/**
 * GUI-facing file surface (design §12): the runtime stays the GUI's whole API. Sending
 * goes through [MessagingService.sendMessage] with
 * picked files; this facade vends receive state, completed-file paths and the user's
 * download/cancel decision. Progress reporting and open land with the GUI surface.
 */
public interface FileTransferService {
    /** Durable receive state for [fileId], or null when this device never took part in it. */
    public suspend fun receiveState(fileId: FileId): FileReceiveSnapshot?

    /**
     * Where the held bytes of [fileId] are: the store copy, or the user's original for a sent
     * reference (a path, or the content URI the GUI picked). Null while a receive is not READY,
     * when the file is not held, and when the source no longer exists.
     */
    public suspend fun localFile(fileId: FileId): FileSource?

    /**
     * Downloads a large file this device declined (above the auto-download limit):
     * drops the local DECLINED row and starts the pull. Re-openable: downloading an
     * already-held or in-flight file is a no-op beyond (re)starting the pull.
     */
    public suspend fun downloadFile(fileId: FileId)

    /**
     * Cancels the download of [fileId] locally: aborts a live pull, drops the pending pull and
     * records DECLINED so nothing auto-downloads it later. Nothing goes on the wire.
     */
    public suspend fun cancelDownload(fileId: FileId)
}
