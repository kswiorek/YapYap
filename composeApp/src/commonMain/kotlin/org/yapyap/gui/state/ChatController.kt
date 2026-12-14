package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.files.AttachedFile
import org.yapyap.gui.media.readMediaSize
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.platform.pickFiles
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.Message
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.OutgoingSend
import org.yapyap.orchestrator.runtime.message.OutgoingSendState
import org.yapyap.orchestrator.runtime.message.PickedFile
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.orchestrator.runtime.message.SendMessageResult
import org.yapyap.orchestrator.runtime.message.SendRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_load_newer_failed
import yapyap.composeapp.generated.resources.chat_load_older_failed
import yapyap.composeapp.generated.resources.chat_message_unavailable
import yapyap.composeapp.generated.resources.chat_open_failed
import yapyap.composeapp.generated.resources.chat_picker_failed
import yapyap.composeapp.generated.resources.chat_send_failed
import yapyap.composeapp.generated.resources.sending_file_refused
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

sealed interface PendingState {
    data object Sending : PendingState
    data class Failed(val reason: String) : PendingState
}

data class PendingMessage(
    val localKey: String,
    val text: String,
    val state: PendingState,
    val at: Instant,
    val replyTo: MessageId? = null,
)

data class ChatUiState(
    val items: List<MessageDisplayItem> = emptyList(),
    /** The room's whole call log, loaded or not: reading a call takes the nodes around it. */
    val calls: List<MessageDisplayItem.Call> = emptyList(),
    val pending: List<PendingMessage> = emptyList(),
    /** Files picked or dropped and not sent yet. */
    val tray: List<AttachedFile> = emptyList(),
    /** This room's sends with files, from preparing until their message is in [items]. */
    val sends: List<OutgoingSend> = emptyList(),
    val hasMoreOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    /** True while the window was opened around an older message and the newer ones are not all loaded. */
    val hasMoreNewer: Boolean = false,
    val loadingNewer: Boolean = false,
    /** The message a jump asked the list to scroll to; the view reports it done with [ChatController.scrolled]. */
    val scrollTarget: MessageId? = null,
    /** The message a jump landed on, for a few seconds. */
    val highlighted: MessageId? = null,
    val sendError: String? = null,
    val openError: String? = null,
    val typingNames: List<String> = emptyList(),
)

/**
 * Screen-scoped controller for one open room. Owns the `RoomMessageWindow`
 * lifecycle (open on start, close on dispose) and the optimistic-send list,
 * deduped by `messageId` when the real item lands (03-ux-patterns.md §1.6), the attach
 * tray, and the reports of sends with files (docs/gui/11-files-and-embeds.md §4). Failures that
 * have no row of their own go to [onError].
 *
 * [localId], [resolveName] and [onError] are read when they are needed, so the owner may
 * back them with state that changes while the controller lives.
 */
class ChatController(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val roomId: RoomId,
    private val localId: () -> AccountId?,
    private val resolveName: (AccountId) -> String?,
    private val onError: (String) -> Unit,
) {
    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()
    private var window: RoomMessageWindow? = null
    private var typingJob: Job? = null
    private var windowJob: Job? = null
    private val pickedBySend = mutableMapOf<Uuid, List<PickedFile>>()
    private val replyBySend = mutableMapOf<Uuid, MessageId?>()
    private val acknowledging = mutableSetOf<Uuid>()
    private var pendingJump: MessageId? = null
    private val flash = JumpFlash(scope) { id -> _state.update { it.copy(highlighted = id) } }

    fun start() {
        // The window lives exactly as long as this job: cancelling it (dispose, or the
        // composition scope going away with the view) closes the window in `finally`.
        // A close launched from dispose would never run once the scope is cancelled,
        // leaving the room registered as open and every later openRoom refused.
        windowJob = scope.launch {
            val w = runGuarded { messaging.openRoom(roomId) }.getOrElse {
                val message = getString(Res.string.chat_open_failed)
                _state.update { it.copy(openError = message) }
                return@launch
            }
            window = w
            try {
                launch { w.calls.collect { calls -> _state.update { it.copy(calls = calls) } } }
                launch {
                    w.displayItems.collect { items ->
                        // Dedupe: drop pending rows whose text now appears as a real item
                        // from the local account (replaced, never duplicated).
                        val me = localId()
                        val realTexts = items
                            .filterIsInstance<MessageDisplayItem.Text>()
                            .filter { it.accountId == me }
                            .map { it.text }.toSet()
                        _state.update {
                            it.copy(
                                items = items,
                                pending = it.pending.filter { p -> p.text !in realTexts },
                                hasMoreOlder = w.hasMoreOlder.value,
                                hasMoreNewer = w.hasMoreNewer.value,
                            )
                        }
                        acknowledgeLandedSends()
                    }
                }
                launch {
                    w.hasMoreOlder.collect { hasMore -> _state.update { it.copy(hasMoreOlder = hasMore) } }
                }
                launch {
                    w.hasMoreNewer.collect { hasMore -> _state.update { it.copy(hasMoreNewer = hasMore) } }
                }
                pendingJump?.let { jumpTo(it) }
                pendingJump = null
                awaitCancellation()
            } finally {
                window = null
                withContext(NonCancellable) { runGuarded { w.close() } }
            }
        }
        scope.launch {
            messaging.outgoingSends.collect { sends ->
                _state.update { it.copy(sends = sends.values.filter { send -> send.roomId == roomId }) }
                acknowledgeLandedSends()
            }
        }
        scope.launch {
            messaging.typingState.collect { typing ->
                val me = localId()
                val names = typing[roomId].orEmpty().filter { it != me }.mapNotNull(resolveName)
                _state.update { it.copy(typingNames = names) }
            }
        }
    }

    fun loadOlder() {
        val w = window ?: return
        if (_state.value.loadingOlder || !_state.value.hasMoreOlder) return
        _state.update { it.copy(loadingOlder = true) }
        scope.launch {
            runGuarded { w.loadOlder(50) }.onFailure { onError(getString(Res.string.chat_load_older_failed)) }
            _state.update { it.copy(loadingOlder = false) }
        }
    }

    fun loadNewer() {
        val w = window ?: return
        if (_state.value.loadingNewer || !_state.value.hasMoreNewer) return
        _state.update { it.copy(loadingNewer = true) }
        scope.launch {
            runGuarded { w.loadNewer(50) }.onFailure { onError(getString(Res.string.chat_load_newer_failed)) }
            _state.update { it.copy(loadingNewer = false) }
        }
    }

    /**
     * Brings the message [id] into view: a loaded message is only scrolled to, any other one reloads the
     * window around it. The target and a short highlight land in the state; a message this room cannot
     * show goes to [onError]. A jump asked for before the window is open waits for it.
     */
    fun jumpTo(id: MessageId) {
        val w = window ?: run {
            pendingJump = id
            return
        }
        scope.launch {
            val loaded = _state.value.items.any { it.messageId == id }
            if (!loaded && !runGuarded { w.jumpTo(id) }.getOrDefault(false)) {
                onError(getString(Res.string.chat_message_unavailable))
                return@launch
            }
            _state.update { it.copy(scrollTarget = id) }
            flash.show(id)
        }
    }

    /** The view has scrolled to [ChatUiState.scrollTarget]. */
    fun scrolled() {
        _state.update { it.copy(scrollTarget = null) }
    }

    /** Reloads the latest messages when the window was opened around an older one. */
    fun jumpToPresent() {
        val w = window ?: return
        scope.launch {
            runGuarded { w.jumpTo(null) }.onFailure { onError(getString(Res.string.chat_load_newer_failed)) }
        }
    }

    /**
     * Sends [text] with the tray's files, as a reply to [replyTo] when set. [onAccepted] runs once the text no longer needs to stay in
     * the composer: at once for a text-only send (its row carries the text and a retry), after the
     * service takes it for a send with files. A refusal leaves the text with the caller.
     */
    fun send(text: String, maxBytes: Int, replyTo: MessageId? = null, onAccepted: () -> Unit = {}) {
        val body = text.trimEnd()
        val attached = _state.value.tray
        if (body.isBlank() && attached.isEmpty()) return
        val overBy = body.encodeToByteArray().size - maxBytes
        if (overBy > 0) {
            scope.launch { showSendError(RefusalText.send(SendRefusal.TooLarge, overBy.toLong())) }
            return
        }
        if (attached.isNotEmpty()) {
            sendWithFiles(
                body, attached.map { it.toPicked() }, attached.mapTo(mutableSetOf()) { it.key }, replyTo, onAccepted,
            )
        } else {
            val key = Uuid.random().toString()
            _state.update {
                it.copy(
                    pending = it.pending + PendingMessage(
                        key,
                        body,
                        PendingState.Sending,
                        Instant.DISTANT_PAST,
                        replyTo
                    ),
                    sendError = null,
                )
            }
            onAccepted()
            scope.launch { sendPending(key, body, replyTo) }
        }
        onComposerTyped()
    }

    private suspend fun sendPending(key: String, body: String, replyTo: MessageId?) {
        val result = runGuarded { messaging.sendMessage(roomId, Message(body, replyTo = replyTo)) }.getOrElse {
            markFailed(key, getString(Res.string.chat_send_failed))
            return
        }
        when (result) {
            // The real item arrives via displayItems; the optimistic row goes now, or at the dedupe
            // if the window has not caught up yet.
            is SendMessageResult.Sent, is SendMessageResult.Preparing ->
                _state.update { it.copy(pending = it.pending.filter { p -> p.localKey != key }) }

            is SendMessageResult.Refused -> markFailed(key, RefusalText.send(result.reason))
        }
    }

    fun retryPending(key: String, maxBytes: Int) {
        val p = _state.value.pending.firstOrNull { it.localKey == key } ?: return
        _state.update { it.copy(pending = it.pending.filter { row -> row.localKey != key }) }
        send(p.text, maxBytes, p.replyTo)
    }

    /** Opens the system file picker and adds what the user chose to the tray. */
    fun attachFromPicker(keepCopyMaxBytes: Long) {
        scope.launch {
            val picked = runGuarded { pickFiles() }.getOrElse {
                onError(getString(Res.string.chat_picker_failed))
                return@launch
            }
            attach(picked, keepCopyMaxBytes)
        }
    }

    /** Adds [files] to the tray; "Keep a copy" starts on for files up to [keepCopyMaxBytes], and stays on when copy-only. */
    fun attach(files: List<LocalFile>, keepCopyMaxBytes: Long) {
        val added = files.map { file ->
            AttachedFile(Uuid.random().toString(), file, keepCopy = file.copyOnly || file.sizeBytes <= keepCopyMaxBytes)
        }
        _state.update { it.copy(tray = it.tray + added) }
        // A picture's size is read off the UI thread; a file sent before it is read goes without one.
        added.forEach { attached ->
            scope.launch {
                val size = readMediaSize(attached.file.source, attached.file.mimeType) ?: return@launch
                _state.update { s -> s.copy(tray = s.tray.map { if (it.key == attached.key) it.copy(mediaSize = size) else it }) }
            }
        }
    }

    fun setKeepCopy(key: String, keepCopy: Boolean) {
        _state.update { s -> s.copy(tray = s.tray.map { if (it.key == key) it.copy(keepCopy = keepCopy) else it }) }
    }

    fun removeAttached(key: String) {
        _state.update { s -> s.copy(tray = s.tray.filter { it.key != key }) }
    }

    /** Sends the failed send's text and the same files again; its own report is dismissed. */
    fun retrySend(sendId: Uuid) {
        val send = _state.value.sends.firstOrNull { it.sendId == sendId } ?: return
        val picked = pickedBySend[sendId] ?: return
        val replyTo = replyBySend[sendId]
        dismissSend(sendId)
        sendWithFiles(send.content, picked, emptySet(), replyTo)
    }

    /** Removes a send's report; while it is still preparing this cancels it. */
    fun dismissSend(sendId: Uuid) {
        pickedBySend.remove(sendId)
        replyBySend.remove(sendId)
        // A failed acknowledge leaves the report in place, where the user can dismiss it again.
        scope.launch { runGuarded { messaging.acknowledgeSend(sendId) } }
    }

    fun dismissSendError() {
        _state.update { it.copy(sendError = null) }
    }

    /** Tells the room this account is typing; the signal drops by itself after a pause. */
    fun onComposerTyped() {
        typingJob?.cancel()
        // Typing signals are best effort: a failed one only means the others see no indicator.
        scope.launch { runGuarded { messaging.setTyping(roomId, true) } }
        typingJob = scope.launch {
            delay(3.seconds)
            runGuarded { messaging.setTyping(roomId, false) }
        }
    }

    /** The tray's files leave it once the send is accepted; a refusal keeps them for another try. */
    private fun sendWithFiles(
        text: String,
        picked: List<PickedFile>,
        trayKeys: Set<String>,
        replyTo: MessageId?,
        onAccepted: () -> Unit = {},
    ) {
        scope.launch {
            val result =
                runGuarded { messaging.sendMessage(roomId, Message(text, picked, replyTo = replyTo)) }.getOrElse {
                showSendError(getString(Res.string.chat_send_failed))
                return@launch
            }
            when (result) {
                is SendMessageResult.Preparing -> {
                    pickedBySend[result.sendId] = picked
                    replyBySend[result.sendId] = replyTo
                    dropFromTray(trayKeys)
                    onAccepted()
                }

                is SendMessageResult.Sent -> {
                    dropFromTray(trayKeys)
                    onAccepted()
                }

                is SendMessageResult.Refused -> showSendError(RefusalText.send(result.reason))
            }
        }
    }

    private fun showSendError(message: String) {
        _state.update { it.copy(sendError = message) }
    }

    private fun dropFromTray(keys: Set<String>) {
        _state.update { s -> s.copy(tray = s.tray.filter { it.key !in keys }, sendError = null) }
    }

    /** A sent report goes once its message is in the window; files it refused are named in a toast. */
    private suspend fun acknowledgeLandedSends() {
        val current = _state.value
        val landed = current.items.mapTo(mutableSetOf()) { it.messageId }
        current.sends.forEach { send ->
            val state = send.state
            if (state is OutgoingSendState.Sent && state.messageId in landed && acknowledging.add(send.sendId)) {
                send.files.forEach { file ->
                    file.refusal?.let {
                        onError(getString(Res.string.sending_file_refused, file.fileName, RefusalText.send(it)))
                    }
                }
                dismissSend(send.sendId)
            }
        }
    }

    private fun markFailed(key: String, reason: String) {
        _state.update { s ->
            s.copy(
                pending = s.pending.map {
                    if (it.localKey == key) it.copy(state = PendingState.Failed(reason)) else it
                },
            )
        }
    }

    /** Ends the typing signal and closes the room window. The signal is best effort: the scope may already be cancelled. */
    fun dispose() {
        typingJob?.cancel()
        scope.launch { runGuarded { messaging.setTyping(roomId, false) } }
        windowJob?.cancel()
    }
}

private fun AttachedFile.toPicked() = PickedFile(file.name, file.mimeType, file.source, keepCopy, mediaSize)
