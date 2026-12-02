package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.Times
import kotlinx.coroutines.flow.collectLatest
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.state.QuoteCache
import org.yapyap.gui.state.SearchController
import org.yapyap.gui.state.SearchScope
import org.yapyap.gui.state.SearchUiState
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_clear_search
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.search_in_thread
import yapyap.composeapp.generated.resources.search_loading_more
import yapyap.composeapp.generated.resources.search_none_body
import yapyap.composeapp.generated.resources.search_none_headline
import yapyap.composeapp.generated.resources.search_panel_title
import yapyap.composeapp.generated.resources.search_placeholder
import yapyap.composeapp.generated.resources.search_prompt_body
import yapyap.composeapp.generated.resources.search_prompt_headline
import yapyap.composeapp.generated.resources.search_scope_all
import yapyap.composeapp.generated.resources.search_scope_room
import yapyap.composeapp.generated.resources.search_searching

/** How close to the last result the list scrolls before the next page is read. */
private const val LOAD_MORE_THRESHOLD = 3

/**
 * Search over the room's whole history, or every room's, newest first, in pages. Each hit is drawn as
 * a message of the [MessageSurface.Search] surface, with its words marked; a click on it calls [onOpen].
 */
@Composable
fun SearchPanel(
    controller: SearchController,
    quotes: QuoteCache,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    localId: AccountId?,
    roomNames: Map<RoomId, String>,
    timestamps24h: Boolean,
    onOpen: (MessageSearchHit) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val ui by controller.state.collectAsState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    SidePanelFrame(stringResource(Res.string.search_panel_title), onClose, modifier) {
        Box(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
            YapTextField(
                ui.query,
                controller::setQuery,
                Modifier.focusRequester(focus),
                placeholder = stringResource(Res.string.search_placeholder),
            )
            Row(Modifier.align(Alignment.CenterEnd).padding(end = 6.dp)) {
                if (ui.query.isEmpty()) {
                    Icon(
                        FontAwesomeIcons.Solid.Search,
                        null,
                        Modifier.padding(end = 6.dp).size(14.dp),
                        colors.iconMuted,
                    )
                } else {
                    YapIconButton(
                        FontAwesomeIcons.Solid.Times,
                        stringResource(Res.string.desc_clear_search),
                        { controller.setQuery("") },
                        size = 14.dp,
                        padding = 4.dp,
                    )
                }
            }
        }
        YapChipChoice(
            options = listOf(
                stringResource(Res.string.search_scope_room) to SearchScope.ThisRoom,
                stringResource(Res.string.search_scope_all) to SearchScope.AllRooms,
            ),
            selected = ui.scope,
            onSelect = controller::setScope,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        )
        when {
            ui.query.isBlank() -> EmptyState(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.search_prompt_headline),
                stringResource(Res.string.search_prompt_body),
            )

            ui.searching -> StatusLine(stringResource(Res.string.search_searching))

            ui.hits.isEmpty() -> EmptyState(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.search_none_headline),
                stringResource(Res.string.search_none_body, ui.query.trim()),
            )

            else -> SearchResults(
                ui, controller, quotes, names, availability, localId, roomNames, timestamps24h,
                onOpen, onRoomRef, onError,
            )
        }
    }
}

@Composable
private fun SearchResults(
    ui: SearchUiState,
    controller: SearchController,
    quotes: QuoteCache,
    names: Map<AccountId, String>,
    availability: Map<AccountId, AvailabilityLabel>,
    localId: AccountId?,
    roomNames: Map<RoomId, String>,
    timestamps24h: Boolean,
    onOpen: (MessageSearchHit) -> Unit,
    onRoomRef: (RoomId) -> Unit,
    onError: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index to listState.layoutInfo.totalItemsCount
        }.collectLatest { (last, total) ->
            if (last != null && last >= total - LOAD_MORE_THRESHOLD) controller.loadMore()
        }
    }
    // Every hit is a group of its own, so its header always shows.
    val groups = remember(ui.hits) { ui.hits.map { it to ChatGroup(it.item.accountId, listOf(it.item)) } }
    val quoteOf = rememberQuoteOf(quotes, remember(ui.hits) { ui.hits.map { it.item } })
    val context = remember(names, availability, localId, roomNames, timestamps24h, quoteOf, ui.terms) {
        MessageContext(
            names, availability, localId, roomNames, timestamps24h, quoteOf,
            surface = MessageSurface.Search, highlight = ui.terms,
        )
    }
    val callbacks = remember(ui.hits, onOpen, onRoomRef, onError) {
        val hitsById = ui.hits.associateBy { it.item.messageId }
        MessageCallbacks(
            onAuthorClick = {},
            onRoomRef = onRoomRef,
            onError = onError,
            onNotice = {},
            onOpen = { item -> hitsById[item.messageId]?.let(onOpen) },
        )
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp), state = listState) {
        items(groups, key = { (hit, _) -> hit.item.messageId.value.toString() }) { (hit, group) ->
            Column {
                HitLocation(hit, ui, roomNames)
                MessageGroup(group, context, callbacks)
            }
        }
        if (ui.loadingMore) item(key = "loading-more") { StatusLine(stringResource(Res.string.search_loading_more)) }
    }
}

/** Where a hit sits, when that is not obvious: its room among all rooms, and the thread it is in. */
@Composable
private fun HitLocation(hit: MessageSearchHit, ui: SearchUiState, roomNames: Map<RoomId, String>) {
    val room = roomNames[hit.roomId] ?: stringResource(Res.string.mention_unknown_room)
    val thread = hit.item.threadRoot?.let { rootId ->
        val root = ui.threadRoots[rootId]
        stringResource(Res.string.search_in_thread, threadTitle(root?.threadName, root))
    }
    val location = listOfNotNull(room.takeIf { ui.scope == SearchScope.AllRooms }, thread).joinToString(" · ")
    if (location.isEmpty()) return
    BasicText(
        location,
        style = yapType.bodyXsMedium.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun StatusLine(text: String) {
    BasicText(
        text,
        style = yapType.bodySm.copy(color = yapColors.textMuted),
        modifier = Modifier.fillMaxWidth().padding(16.dp),
    )
}
