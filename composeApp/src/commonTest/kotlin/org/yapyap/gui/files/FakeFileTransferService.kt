package org.yapyap.gui.files

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.protocol.FileId

/** Serves [states] and [stored], counts reads per file, and records the user's actions. */
class FakeFileTransferService : FileTransferService {
    val states = mutableMapOf<FileId, FileState>()
    var stored: List<StoredFile> = emptyList()
    var storedReads = 0
    val reads = mutableMapOf<FileId, Int>()
    val actions = mutableListOf<Pair<String, FileId>>()

    /** Runs inside [fileState] after the state is taken, to land a change mid-read. */
    var duringRead: (suspend (FileId) -> Unit)? = null

    private val changes = MutableSharedFlow<FileId>(extraBufferCapacity = Int.MAX_VALUE)
    override val fileChanges: SharedFlow<FileId> = changes

    fun change(fileId: FileId, state: FileState) {
        states[fileId] = state
        changes.tryEmit(fileId)
    }

    override suspend fun fileState(fileId: FileId): FileState {
        reads[fileId] = (reads[fileId] ?: 0) + 1
        val state = states[fileId] ?: FileState.NotDownloaded
        duringRead?.invoke(fileId)
        return state
    }

    override suspend fun storedFiles(): List<StoredFile> {
        storedReads++
        return stored
    }

    override suspend fun downloadFile(fileId: FileId) {
        actions += "download" to fileId
    }

    override suspend fun cancelDownload(fileId: FileId) {
        actions += "cancel" to fileId
    }

    override suspend fun deleteFile(fileId: FileId) {
        actions += "delete" to fileId
    }
}
