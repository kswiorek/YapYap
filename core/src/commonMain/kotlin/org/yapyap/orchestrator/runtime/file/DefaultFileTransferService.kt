package org.yapyap.orchestrator.runtime.file

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.merge
import org.yapyap.orchestrator.file.FileChanges
import org.yapyap.orchestrator.file.FileDescriptor
import org.yapyap.orchestrator.file.FileDescriptorReader
import org.yapyap.orchestrator.file.FileDescriptorStatus
import org.yapyap.orchestrator.file.FileReceiveReader
import org.yapyap.orchestrator.file.FileReceiveRow
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.PendingFilePullReader
import org.yapyap.orchestrator.file.PendingFilePullStatus
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.orchestrator.store.MessageRepository
import org.yapyap.protocol.FileId

private val ARRIVING = setOf(FileReceiveStatus.IN_FLIGHT, FileReceiveStatus.STALLED)

/**
 * The GUI's view of files: reads of the descriptor, receive and pull-row tables (and the message
 * attachments for where a file came from), their writers' change feeds, and the user's download,
 * cancel and delete, which the pull coordinator carries out.
 */
internal class DefaultFileTransferService(
    private val descriptors: FileDescriptorReader,
    private val receives: FileReceiveReader,
    private val pulls: PendingFilePullReader,
    private val messages: MessageRepository,
    private val files: FileAccess,
    private val control: FileUserControl,
    changes: List<FileChanges>,
) : FileTransferService {
    override val fileChanges: Flow<FileId> = changes.map { it.changes }.merge()

    override suspend fun fileState(fileId: FileId): FileState =
        state(fileId, descriptors.findById(fileId), receives.find(fileId))

    override suspend fun storedFiles(): List<StoredFile> {
        val origins = messages.findFileOrigins().associate { origin ->
            origin.fileId to FileOrigin(origin.messageId, origin.roomId, origin.senderAccountId, origin.createdAt)
        }
        val stored = descriptors.stored()
        val held = stored.mapTo(HashSet()) { it.manifest.fileId }
        val fromDescriptors = stored.map { descriptor ->
            StoredFile(
                fileId = descriptor.manifest.fileId,
                fileName = descriptor.manifest.fileName,
                mimeType = descriptor.manifest.mimeType,
                totalBytes = descriptor.manifest.totalBytes,
                storage = descriptor.storage,
                createdAt = descriptor.createdAt,
                origin = origins[descriptor.manifest.fileId],
                state = state(descriptor.manifest.fileId, descriptor, receives.find(descriptor.manifest.fileId)),
            )
        }
        val arriving = receives.active().filter { it.manifest.fileId !in held }.map { row ->
            StoredFile(
                fileId = row.manifest.fileId,
                fileName = row.manifest.fileName,
                mimeType = row.manifest.mimeType,
                totalBytes = row.manifest.totalBytes,
                storage = null,
                createdAt = row.createdAt,
                origin = origins[row.manifest.fileId],
                state = state(row.manifest.fileId, null, row),
            )
        }
        return (fromDescriptors + arriving).sortedByDescending { it.createdAt }
    }

    override suspend fun downloadFile(fileId: FileId) = control.downloadFile(fileId)

    override suspend fun cancelDownload(fileId: FileId) = control.cancelDownload(fileId)

    override suspend fun deleteFile(fileId: FileId) = control.deleteFile(fileId)

    /** docs/modules/file/gui-surface.md §3.2: the rows, checked in this order. */
    private suspend fun state(fileId: FileId, descriptor: FileDescriptor?, receive: FileReceiveRow?): FileState {
        if (descriptor?.status == FileDescriptorStatus.DELETED) return FileState.NotDownloaded
        if (descriptor?.status == FileDescriptorStatus.HELD &&
            (receive == null || receive.status == FileReceiveStatus.READY) &&
            files.size(descriptor.source) != null
        ) {
            return FileState.Available(descriptor.source)
        }
        if (receive != null && receive.status in ARRIVING) {
            return FileState.Receiving(
                receivedBytes = receive.contiguousBytes,
                totalBytes = receive.manifest.totalBytes,
                stalled = receive.status == FileReceiveStatus.STALLED,
            )
        }
        pulls.find(fileId)?.let { pull ->
            return FileState.Requesting(unavailable = pull.status == PendingFilePullStatus.UNAVAILABLE)
        }
        return when (receive?.status) {
            FileReceiveStatus.NO_SPACE -> FileState.NoSpace
            FileReceiveStatus.FAILED -> FileState.Failed
            FileReceiveStatus.IN_FLIGHT,
            FileReceiveStatus.STALLED,
            FileReceiveStatus.READY,
            FileReceiveStatus.DECLINED,
            null,
                -> FileState.NotDownloaded
        }
    }
}
