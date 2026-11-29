package org.yapyap.orchestrator.runtime.file

import org.yapyap.orchestrator.file.FileDescriptorReader
import org.yapyap.orchestrator.file.FileDescriptorStatus
import org.yapyap.orchestrator.file.FileReceiveReader
import org.yapyap.orchestrator.file.FileReceiveStatus
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.file.FileStore
import org.yapyap.orchestrator.file.FileUserControl
import org.yapyap.orchestrator.file.io.FileAccess
import org.yapyap.protocol.FileId

/**
 * The GUI's view of received files: reads of the receive and descriptor tables, and the user's
 * download and cancel, which the pull coordinator carries out.
 */
internal class DefaultFileTransferService(
    private val receives: FileReceiveReader,
    private val descriptors: FileDescriptorReader,
    private val files: FileAccess,
    private val control: FileUserControl,
    private val store: FileStore,
) : FileTransferService {
    override suspend fun receiveState(fileId: FileId): FileReceiveSnapshot? {
        val row = receives.find(fileId) ?: return null
        return FileReceiveSnapshot(
            fileId = row.fileId,
            status = row.status,
            contiguousBytes = row.contiguousBytes,
            totalBytes = row.totalBytes,
        )
    }

    override suspend fun localFile(fileId: FileId): FileSource? {
        val row = receives.find(fileId)
        if (row != null && row.status != FileReceiveStatus.READY) return null
        val descriptor = descriptors.findById(fileId) ?: return null
        if (descriptor.status != FileDescriptorStatus.HELD) return null
        val source = descriptor.source
        if (files.size(source) == null) return null
        store.touch(fileId)
        return source
    }

    override suspend fun downloadFile(fileId: FileId) = control.downloadFile(fileId)

    override suspend fun cancelDownload(fileId: FileId) = control.cancelDownload(fileId)
}
