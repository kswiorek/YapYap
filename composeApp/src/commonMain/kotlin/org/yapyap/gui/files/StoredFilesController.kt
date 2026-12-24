package org.yapyap.gui.files

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.file.StoredFile
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The files page's list (docs/modules/gui/11-files-and-embeds.md §5.2). Reads everything this device stores
 * once when [start]ed, then again once a burst of `fileChanges` has been quiet for [debounce]. A
 * change that lands during a read is taken by the next read, never lost.
 */
class StoredFilesController(
    private val scope: CoroutineScope,
    private val files: FileTransferService,
    private val debounce: Duration = 500.milliseconds,
    private val onError: () -> Unit,
) {
    private val _stored = MutableStateFlow<List<StoredFile>>(emptyList())

    val stored: StateFlow<List<StoredFile>> = _stored.asStateFlow()

    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Runs until the returned [Job] is cancelled. */
    fun start(): Job = scope.launch {
        launch(start = CoroutineStart.UNDISPATCHED) {
            files.fileChanges.collect { wake.trySend(Unit) }
        }
        read()
        while (true) {
            wake.receive()
            delay(debounce)
            wake.tryReceive()
            read()
        }
    }

    /** A failed read keeps the list already shown. */
    private suspend fun read() {
        runGuarded { files.storedFiles() }
            .onSuccess { _stored.value = it }
            .onFailure { onError() }
    }
}
