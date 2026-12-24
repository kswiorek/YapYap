package org.yapyap.orchestrator.runtime.file

import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStorage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.time.Instant

/**
 * What this device has of one file, for rendering an attachment or a files-page row
 * (docs/modules/file/gui-surface.md §3.2). Read with [FileTransferService.fileState]; re-read when
 * [FileTransferService.fileChanges] names the file.
 */
public sealed interface FileState {
    /** On this device: [source] can be read for a preview or opened. */
    public data class Available(val source: FileSource) : FileState

    /** Arriving: the verified prefix is [receivedBytes] of [totalBytes]; [stalled] while no source moves it. */
    public data class Receiving(
        val receivedBytes: Long,
        val totalBytes: Long,
        val stalled: Boolean,
    ) : FileState

    /** Asked for, no bytes yet; [unavailable] when no holder has answered with it. */
    public data class Requesting(val unavailable: Boolean) : FileState

    /** Not here: never downloaded, cancelled, deleted, or lost. [FileTransferService.downloadFile] gets it. */
    public data object NotDownloaded : FileState

    /** Refused for lack of space; never retried by itself. [FileTransferService.downloadFile] tries again. */
    public data object NoSpace : FileState

    /** Its blocks kept failing verification. [FileTransferService.downloadFile] tries again. */
    public data object Failed : FileState
}

/** One row of the files page: a file this device stores, or one still arriving. */
public data class StoredFile(
    val fileId: FileId,
    val fileName: String,
    val mimeType: String?,
    val totalBytes: Long,
    /** COPY uses app storage, REFERENCE is the user's original; null while the file is still arriving. */
    val storage: FileStorage?,
    val createdAt: Instant,
    /** The first message that attached it; null only while its send is still preparing. */
    val origin: FileOrigin?,
    val state: FileState,
)

/** The earliest message that attached a file: who sent it, where, and when. */
public data class FileOrigin(
    val messageId: MessageId,
    val roomId: RoomId,
    val senderAccountId: AccountId,
    val sentAt: Instant,
)
