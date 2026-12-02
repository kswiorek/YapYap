package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.SearchCursor
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.search_failed
import kotlin.time.Duration.Companion.milliseconds

private val QUERY_DEBOUNCE = 250.milliseconds

/** Which messages a search covers. */
enum class SearchScope { ThisRoom, AllRooms }

/**
 * The search as the panel shows it. [hits] are newest first and grow with each page; [terms] mark the
 * matches in them. [searching] is true from a query change until its first page arrives, [loadingMore]
 * while a later page is read. [threadRoots] holds the message that started each thread a hit sits in
 * (null when it is not available), which names the thread.
 */
data class SearchUiState(
    val query: String = "",
    val scope: SearchScope = SearchScope.ThisRoom,
    val hits: List<MessageSearchHit> = emptyList(),
    val terms: SearchTerms? = null,
    val hasMore: Boolean = false,
    val searching: Boolean = false,
    val loadingMore: Boolean = false,
    val threadRoots: Map<MessageId, MessageDisplayItem.Text?> = emptyMap(),
)

/**
 * Controller of the search panel: a query change starts a new search after a short pause (the previous
 * one is cancelled), [loadMore] reads the next page of the current one. It outlives a room switch, so
 * opening a hit in another room keeps the results; [setRoom] names the room [SearchScope.ThisRoom]
 * searches. Failures go to [onError].
 */
class SearchController(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val onError: (String) -> Unit,
) {
    private val _state = MutableStateFlow(SearchUiState())
    val state: StateFlow<SearchUiState> = _state.asStateFlow()
    private var job: Job? = null
    private var next: SearchCursor? = null
    private var roomId: RoomId? = null

    /** The room the user is in; a this-room search starts over when it changes. */
    fun setRoom(roomId: RoomId?) {
        if (roomId == this.roomId) return
        this.roomId = roomId
        if (_state.value.scope == SearchScope.ThisRoom) restart()
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        restart()
    }

    fun setScope(scope: SearchScope) {
        if (scope == _state.value.scope) return
        _state.update { it.copy(scope = scope) }
        restart()
    }

    /** Reads the page after the last hit; nothing while a page is already being read. */
    fun loadMore() {
        val after = next ?: return
        val current = _state.value
        if (current.searching || current.loadingMore) return
        _state.update { it.copy(loadingMore = true) }
        job = scope.launch { readPage(after) }
    }

    private fun restart() {
        job?.cancel()
        next = null
        val blank = _state.value.query.isBlank()
        _state.update {
            it.copy(hits = emptyList(), terms = null, hasMore = false, searching = !blank, loadingMore = false)
        }
        if (blank) return
        job = scope.launch {
            delay(QUERY_DEBOUNCE)
            readPage(after = null)
        }
    }

    private suspend fun readPage(after: SearchCursor?) {
        val current = _state.value
        val inRoom = when (current.scope) {
            SearchScope.ThisRoom -> roomId ?: return
            SearchScope.AllRooms -> null
        }
        val page = runGuarded { messaging.search(current.query, inRoom, after) }.getOrElse {
            _state.update { it.copy(searching = false, loadingMore = false) }
            onError(getString(Res.string.search_failed))
            return
        }
        val roots = page.hits.mapNotNull { it.item.threadRoot }.distinct().filter { it !in current.threadRoots }
            .associateWith { runGuarded { messaging.getMessage(it) }.getOrNull() as? MessageDisplayItem.Text }
        next = page.next
        _state.update {
            it.copy(
                hits = if (after == null) page.hits else it.hits + page.hits,
                terms = page.terms,
                hasMore = page.next != null,
                searching = false,
                loadingMore = false,
                threadRoots = it.threadRoots + roots,
            )
        }
    }
}
