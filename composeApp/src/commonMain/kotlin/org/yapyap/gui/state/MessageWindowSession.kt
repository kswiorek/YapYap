package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.RoomMessageWindow
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_load_newer_failed
import yapyap.composeapp.generated.resources.chat_load_older_failed
import yapyap.composeapp.generated.resources.chat_message_unavailable

/**
 * Owns one paged [RoomMessageWindow] for a screen: opens it for the lifetime of a job, closes it when that
 * job is cancelled, collects its page flags, and runs the shared paging/jump/highlight operations. The
 * controller supplies its state accessors and mutations so chat and threads keep their own domain state.
 */
internal class MessageWindowSession(
    private val scope: CoroutineScope,
    private val onError: (String) -> Unit,
    private val openFailedMessage: StringResource,
    private val onOpenFailed: (String) -> Unit,
    private val items: () -> List<MessageDisplayItem>,
    private val loadingOlder: () -> Boolean,
    private val hasMoreOlder: () -> Boolean,
    private val loadingNewer: () -> Boolean,
    private val hasMoreNewer: () -> Boolean,
    private val onLoaded: suspend (items: List<MessageDisplayItem>, hasMoreOlder: Boolean, hasMoreNewer: Boolean) -> Unit,
    private val onHasMoreOlder: (Boolean) -> Unit,
    private val onHasMoreNewer: (Boolean) -> Unit,
    private val onLoadingOlder: (Boolean) -> Unit,
    private val onLoadingNewer: (Boolean) -> Unit,
    private val onScrollTarget: (MessageId?) -> Unit,
    private val onHighlighted: (MessageId?) -> Unit,
) {
    private var window: RoomMessageWindow? = null
    private var windowJob: Job? = null
    private var pendingJump: MessageId? = null
    private val flash = JumpFlash(scope, onHighlighted)

    private val _jumping = MutableStateFlow(false)

    /** Whether a jump is under way: from when it is asked for until the view has scrolled to its target or it failed. */
    val jumping: StateFlow<Boolean> = _jumping.asStateFlow()

    /**
     * Opens a window in a job that lives until [cancel]: cancelling it closes the window in `finally`.
     * [onWindowOpened] runs inside that job once the window is open, [reveal] scrolls to and highlights an
     * already loaded target, and [clearPendingJump] drops a jump left over from the previous surface.
     */
    fun open(
        openWindow: suspend () -> RoomMessageWindow,
        reveal: MessageId? = null,
        clearPendingJump: Boolean = false,
        onWindowOpened: suspend (RoomMessageWindow, CoroutineScope) -> Unit = { _, _ -> },
    ) {
        val previous = windowJob
        if (clearPendingJump) {
            pendingJump = null
            _jumping.value = false
        }
        // A close launched from cancel would never run once the scope is cancelled, leaving the room
        // registered as open and every later open refused, so the close runs in NonCancellable.
        windowJob = scope.launch {
            previous?.cancelAndJoin()
            val w = runGuarded { openWindow() }.getOrElse {
                onOpenFailed(getString(openFailedMessage))
                return@launch
            }
            window = w
            try {
                onWindowOpened(w, this)
                launch {
                    w.displayItems.collect { items ->
                        onLoaded(items, w.hasMoreOlder.value, w.hasMoreNewer.value)
                    }
                }
                launch { w.hasMoreOlder.collect { more -> onHasMoreOlder(more) } }
                launch { w.hasMoreNewer.collect { more -> onHasMoreNewer(more) } }
                pendingJump?.let { jumpTo(it) }
                pendingJump = null
                reveal?.let { reveal(it) }
                awaitCancellation()
            } finally {
                window = null
                withContext(NonCancellable) { runGuarded { w.close() } }
            }
        }
    }

    fun cancel() {
        windowJob?.cancel()
        windowJob = null
    }

    fun loadOlder() {
        val w = window ?: return
        if (loadingOlder() || !hasMoreOlder()) return
        onLoadingOlder(true)
        scope.launch {
            runGuarded { w.loadOlder(50) }.onFailure { onError(getString(Res.string.chat_load_older_failed)) }
            onLoadingOlder(false)
        }
    }

    fun loadNewer() {
        val w = window ?: return
        if (loadingNewer() || !hasMoreNewer()) return
        onLoadingNewer(true)
        scope.launch {
            runGuarded { w.loadNewer(50) }.onFailure { onError(getString(Res.string.chat_load_newer_failed)) }
            onLoadingNewer(false)
        }
    }

    /**
     * Brings the message [id] into view: a loaded message is only scrolled to, any other one reloads the
     * window around it. The target and a short highlight land in the state; a message this window cannot
     * show goes to [onError]. A jump asked for before the window is open waits for it.
     */
    fun jumpTo(id: MessageId) {
        _jumping.value = true
        val w = window ?: run {
            pendingJump = id
            return
        }
        scope.launch {
            val loaded = items().any { it.messageId == id }
            if (!loaded && !runGuarded { w.jumpTo(id) }.getOrDefault(false)) {
                _jumping.value = false
                onError(getString(Res.string.chat_message_unavailable))
                return@launch
            }
            // The view takes a target missing from the items as final, so they hold the new page first.
            onLoaded(w.displayItems.value, w.hasMoreOlder.value, w.hasMoreNewer.value)
            reveal(id)
        }
    }

    /** The view has scrolled to the target. */
    fun scrolled() {
        onScrollTarget(null)
        _jumping.value = false
    }

    /** Reloads the latest messages when the window was opened around an older one. */
    fun jumpToPresent() {
        val w = window ?: return
        scope.launch {
            runGuarded { w.jumpTo(null) }.onFailure { onError(getString(Res.string.chat_load_newer_failed)) }
        }
    }

    private fun reveal(id: MessageId) {
        onScrollTarget(id)
        flash.show(id)
    }
}
