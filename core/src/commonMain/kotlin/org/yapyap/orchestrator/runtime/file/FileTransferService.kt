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

//TODO [File GUI]: list held files; download, cancel, delete, progress and open on a screen

/**
 * GUI-facing file surface (design §12): the runtime stays the GUI's whole API. Sending
 * goes through [MessagingService.sendMessage] with
 * picked files; this facade vends receive state, local file sources and the user's
 * download/cancel/delete decision. Progress reporting and open land with the GUI surface.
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
     * Downloads [fileId] now: a DECLINED or FAILED receive or a DELETED descriptor is cleared,
     * the pull row is created and the pull starts at once. No-op when the file is held or already
     * being received (IN_FLIGHT or STALLED).
     */
    public suspend fun downloadFile(fileId: FileId)

    /**
     * Cancels [fileId]'s download: aborts a live pull and drops the pull row. A receive already in
     * progress goes DECLINED (its `.part` and staged rows drop, the transfer authors are answered),
     * so a late relay copy is refused. Nothing is recorded when nothing was being fetched.
     */
    public suspend fun cancelDownload(fileId: FileId)

    /**
     * Deletes [fileId]: blocks every later fetch, cancels its live transfers and removes the local
     * copy. A no-op when no descriptor exists; [cancelDownload] covers a file being received.
     */
    public suspend fun deleteFile(fileId: FileId)
}
