package org.yapyap.gui.files

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.protocol.FileId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.file_cancel_failed
import yapyap.composeapp.generated.resources.file_delete_failed
import yapyap.composeapp.generated.resources.file_download_failed
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** The shell's [FilesController], for every view that shows a file. */
val LocalFilesController = staticCompositionLocalOf<FilesController> { error("No files controller provided") }

/**
 * The [FileState] of every file on screen (docs/modules/gui/11-files-and-embeds.md §3.1). Composables
 * [watch] a file while shown; the controller re-reads a watched file when `fileChanges` names it,
 * conflated to one read per file per [refreshInterval], since progress fires on every block.
 * User actions run on [scope] and report failures through [onError].
 */
class FilesController(
    private val scope: CoroutineScope,
    private val files: FileTransferService,
    private val refreshInterval: Duration = 150.milliseconds,
    private val onError: (String) -> Unit,
) {
    private val _states = MutableStateFlow<Map<FileId, FileState>>(emptyMap())

    /**
     * Watched files whose state has been read, plus the last state of up to [RETAINED_UNWATCHED]
     * files shown recently. A watched file is missing only until its first read.
     */
    val states: StateFlow<Map<FileId, FileState>> = _states.asStateFlow()

    private val watchCounts = MutableStateFlow<Map<FileId, Int>>(emptyMap())

    /** Unwatched files whose last state is kept, oldest first. */
    private val retained = MutableStateFlow<List<FileId>>(emptyList())
    private val dirty = MutableStateFlow<Set<FileId>>(emptySet())
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /**
     * Starts listening, before any read: a change that lands while a file's first read is in
     * flight is then read again rather than lost.
     */
    fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            files.fileChanges.collect { fileId -> if (fileId in watchCounts.value) markDirty(fileId) }
        }
        scope.launch {
            while (true) {
                wake.receive()
                dirty.getAndUpdate { emptySet() }.forEach { refresh(it) }
                delay(refreshInterval)
            }
        }
    }

    /**
     * Starts showing [fileId]; counted, so two views of one file share its state. A file shown
     * recently keeps its last state while it is read again, so a message scrolled back into a list
     * comes back at its full size: drawn as a card first, it would grow under the scroll and jump.
     */
    fun watch(fileId: FileId) {
        val before = watchCounts.getAndUpdate { it + (fileId to (it[fileId] ?: 0) + 1) }
        retained.update { it - fileId }
        if (fileId !in before) markDirty(fileId)
    }

    /** Stops showing [fileId]; past [RETAINED_UNWATCHED] recently shown files, the oldest state is dropped. */
    fun unwatch(fileId: FileId) {
        watchCounts.update { counts ->
            val count = counts[fileId] ?: return@update counts
            if (count > 1) counts + (fileId to count - 1) else counts - fileId
        }
        if (fileId in watchCounts.value) return
        val kept = retained.updateAndGet { (it - fileId + fileId).takeLast(RETAINED_UNWATCHED) }
        _states.update { states -> states.filterKeys { it in watchCounts.value || it in kept } }
    }

    fun download(fileId: FileId) = act(Res.string.file_download_failed) { files.downloadFile(fileId) }

    fun cancel(fileId: FileId) = act(Res.string.file_cancel_failed) { files.cancelDownload(fileId) }

    fun delete(fileId: FileId) = act(Res.string.file_delete_failed) { files.deleteFile(fileId) }

    private fun markDirty(fileId: FileId) {
        dirty.update { it + fileId }
        wake.trySend(Unit)
    }

    /** A failed read keeps the last state shown; the file's next change reads it again. */
    private suspend fun refresh(fileId: FileId) {
        val state = runGuarded { files.fileState(fileId) }.getOrNull() ?: return
        if (fileId in watchCounts.value) _states.update { it + (fileId to state) }
    }

    private fun act(failure: StringResource, action: suspend () -> Unit) {
        scope.launch {
            if (runGuarded { action() }.isFailure) onError(getString(failure))
        }
    }
}

/** Recently shown files whose state outlives their view; a few hundred bytes each. */
private const val RETAINED_UNWATCHED = 256
