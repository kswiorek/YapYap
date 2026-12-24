package org.yapyap.orchestrator.runtime.file

import kotlinx.coroutines.flow.Flow
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.protocol.FileId

/**
 * GUI-facing file surface (design §12, docs/modules/file/gui-surface.md): the runtime stays the GUI's
 * whole API. Sending goes through [MessagingService.sendMessage] with picked files, and a
 * message's attachments come with its display item; this facade says what this device has of
 * each file, lists what it stores, and carries the user's download, cancel and delete.
 */
public interface FileTransferService {
    /**
     * A file's state may have changed: re-read it with [fileState], and [storedFiles] if the files
     * page is open. Carries only the id; it fires on every receive progress step, so conflate per
     * file. Hot: only changes after collection starts are seen.
     */
    public val fileChanges: Flow<FileId>

    /** What this device has of [fileId]; [FileState.NotDownloaded] when it never took part in it. */
    public suspend fun fileState(fileId: FileId): FileState

    /**
     * Everything this device stores, newest first: received and sent files (copies and
     * references) and downloads in progress. Deleted files are not listed.
     */
    public suspend fun storedFiles(): List<StoredFile>

    /**
     * Downloads [fileId] now: a cancelled, failed or no-space receive or a deleted file is
     * cleared, and the pull starts at once. No-op when the file is available or already arriving.
     */
    public suspend fun downloadFile(fileId: FileId)

    /**
     * Cancels [fileId]'s download: aborts a live pull and drops the request. A receive already in
     * progress ends (its partial bytes are dropped, the senders are answered), so a late relay copy
     * is refused. Nothing is recorded when nothing was being fetched.
     */
    public suspend fun cancelDownload(fileId: FileId)

    /**
     * Deletes [fileId]: blocks every later fetch, cancels its live transfers and removes the local
     * copy (a referenced original is never touched). Only [downloadFile] fetches it again. A no-op
     * for a file this device does not store; [cancelDownload] covers a file still arriving.
     */
    public suspend fun deleteFile(fileId: FileId)
}
