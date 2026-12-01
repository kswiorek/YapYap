package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.orchestrator.runtime.message.ThreadSummary
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_load_older_failed
import yapyap.composeapp.generated.resources.chat_send_failed
import yapyap.composeapp.generated.resources.threads_load_failed
import yapyap.composeapp.generated.resources.threads_open_failed

/** One thread of the room as its list row shows it: the summary and the message that started it, when readable. */
data class ThreadListEntry(val summary: ThreadSummary, val root: MessageDisplayItem?)

/**
 * The thread being read. [name] is the editable title of a thread the user is starting: non-null until
 * its first message is sent, and only shown while [items] is empty.
 */
data class OpenThreadState(
    val rootId: MessageId,
    val root: MessageDisplayItem? = null,
    val items: List<MessageDisplayItem> = emptyList(),
    val hasMoreOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    val name: String? = null,
    val openFailed: Boolean = false,
) {
    val naming: Boolean get() = name != null && items.isEmpty()
}

data class ThreadsUiState(
    val threads: List<ThreadListEntry> = emptyList(),
    val open: OpenThreadState? = null,
)

/**
 * Controller of one room's threads panel: the thread list (re-read when a message arrives in the
 * room) and at most one open thread, whose `RoomMessageWindow` lives exactly as long as it is open.
 * Failures go to [onError].
 */
class ThreadsController(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val roomId: RoomId,
    private val onError: (String) -> Unit,
) {
    private val _state = MutableStateFlow(ThreadsUiState())
    val state: StateFlow<ThreadsUiState> = _state.asStateFlow()
    private var window: RoomMessageWindow? = null
    private var threadJob: Job? = null

    /** Reads the list now and again whenever this room receives a message. */
    fun start() {
        scope.launch { refresh() }
        scope.launch {
            messaging.incomingMessageEvents.collect { if (it.roomId == roomId) refresh() }
        }
    }

    /**
     * Opens the thread rooted at [rootId], closing the one open before. A non-null [createName] marks a
     * thread the user is starting: the name field shows, prefilled, until the first message is sent.
     */
    fun openThread(rootId: MessageId, createName: String?) {
        val previous = threadJob
        val name = createName?.take(messaging.maxThreadNameChars)
        _state.update { it.copy(open = OpenThreadState(rootId, name = name)) }
        // The window lives exactly as long as this job: cancelling it closes the window in `finally`.
        threadJob = scope.launch {
            previous?.cancelAndJoin()
            val w = runGuarded { messaging.openThread(roomId, rootId) }.getOrElse {
                val message = getString(Res.string.threads_open_failed)
                _state.update { s -> s.copy(open = s.open?.copy(openFailed = true)) }
                onError(message)
                return@launch
            }
            window = w
            try {
                val root = runGuarded { messaging.getMessage(rootId) }.getOrNull()
                _state.update { s -> s.copy(open = s.open?.copy(root = root)) }
                launch {
                    w.displayItems.collect { items ->
                        _state.update { s ->
                            s.copy(
                                open = s.open?.copy(
                                    items = items,
                                    hasMoreOlder = w.hasMoreOlder.value
                                )
                            )
                        }
                    }
                }
                launch {
                    w.hasMoreOlder.collect { more -> _state.update { s -> s.copy(open = s.open?.copy(hasMoreOlder = more)) } }
                }
                awaitCancellation()
            } finally {
                window = null
                withContext(NonCancellable) { runGuarded { w.close() } }
            }
        }
    }

    /** Back to the list: the open thread's window is closed. */
    fun closeThread() {
        threadJob?.cancel()
        threadJob = null
        _state.update { it.copy(open = null) }
    }

    fun loadOlder() {
        val w = window ?: return
        val open = _state.value.open ?: return
        if (open.loadingOlder || !open.hasMoreOlder) return
        _state.update { s -> s.copy(open = s.open?.copy(loadingOlder = true)) }
        scope.launch {
            runGuarded { w.loadOlder(50) }.onFailure { onError(getString(Res.string.chat_load_older_failed)) }
            _state.update { s -> s.copy(open = s.open?.copy(loadingOlder = false)) }
        }
    }

    fun setName(name: String) {
        val capped = name.take(messaging.maxThreadNameChars)
        _state.update { s -> s.copy(open = s.open?.takeIf { it.name != null }?.copy(name = capped) ?: s.open) }
    }

    /**
     * Sends [text] into the open thread; the first message of a new thread carries its name. [onAccepted]
     * runs once the text may leave the composer, a refusal leaves it with the caller.
     */
    fun send(text: String, maxBytes: Int, onAccepted: () -> Unit = {}) {
        val open = _state.value.open ?: return
        val body = text.trimEnd()
        if (body.isBlank()) return
        val overBy = body.encodeToByteArray().size - maxBytes
        val name = if (open.naming) open.name?.trim()?.takeIf { it.isNotEmpty() } else null
        scope.launch {
            if (overBy > 0) {
                onError(RefusalText.send(SendRefusal.TooLarge, overBy.toLong()))
                return@launch
            }
            val result = runGuarded {
                messaging.sendMessage(roomId, Message(body, threadRoot = open.rootId, threadName = name))
            }.getOrElse {
                onError(getString(Res.string.chat_send_failed))
                return@launch
            }
            when (result) {
                is SendMessageResult.Refused -> onError(RefusalText.send(result.reason))
                is SendMessageResult.Sent, is SendMessageResult.Preparing -> {
                    _state.update { s ->
                        s.copy(open = s.open?.takeIf { it.rootId == open.rootId }?.copy(name = null) ?: s.open)
                    }
                    onAccepted()
                    refresh()
                }
            }
        }
    }

    /** Closes the open thread's window; the list keeps its last read. */
    fun dispose() {
        threadJob?.cancel()
    }

    private suspend fun refresh() {
        val list = runGuarded { messaging.threads(roomId) }.getOrElse {
            onError(getString(Res.string.threads_load_failed))
            return
        }
        val entries = list.map { ThreadListEntry(it, runGuarded { messaging.getMessage(it.rootId) }.getOrNull()) }
        _state.update { it.copy(threads = entries) }
    }
}
