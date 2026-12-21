package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.collectLatest
import org.yapyap.gui.components.YapScrollbar
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.yapColors
import org.yapyap.protocol.MessageId

/** How close to the first or last row the list scrolls before it loads older or newer messages. */
private const val LOAD_MORE_THRESHOLD = 3

/**
 * The message column shared by a room's chat and an open thread: [header], a rule, the message list with
 * its jump-to-present pill, then [bottom] (the composer and what sits above it).
 *
 * [empty], when given, replaces the list (a room with nothing in it yet). [listHeader] and [listFooter]
 * add the surface's own rows around the message groups: a thread's root, a chat's outgoing sends.
 * [overlay] draws over the list area only, so it never covers the composer.
 */
@Composable
internal fun MessagePane(
    rows: List<ChatGroup>,
    context: MessageContext,
    callbacks: MessageCallbacks,
    listState: LazyListState,
    rowHeights: RowHeights,
    showJumpToPresent: Boolean,
    onJumpToPresent: () -> Unit,
    header: @Composable () -> Unit,
    bottom: @Composable ColumnScope.() -> Unit,
    modifier: Modifier = Modifier,
    empty: (@Composable () -> Unit)? = null,
    listHeader: LazyListScope.() -> Unit = {},
    listFooter: LazyListScope.() -> Unit = {},
    overlay: @Composable BoxScope.() -> Unit = {},
) {
    val colors = yapColors
    Column(modifier.background(colors.bgChat)) {
        header()
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (empty != null) {
                empty()
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    listHeader()
                    items(rows, key = { it.key }) { row ->
                        // Rows load media on their own; a row scrolled back in keeps its height meanwhile.
                        Box(Modifier.holdRowHeight(row.key, rowHeights)) {
                            MessageGroup(row, context, callbacks)
                        }
                    }
                    listFooter()
                }
                YapScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(vertical = 4.dp))
            }
            if (showJumpToPresent) {
                JumpToPresent(
                    onClick = onJumpToPresent,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                )
            }
            overlay()
        }
        bottom()
    }
}

/**
 * Scrolls a message list to its very end. Scrolling to the last row alone shows that row's top, and the newest
 * group can be taller than the list: a run of messages from one author, or any group once the soft keyboard has
 * made the list short.
 */
internal suspend fun LazyListState.scrollToEnd() {
    runGuarded {
        scrollToItem(maxOf(0, layoutInfo.totalItemsCount - 1))
        val last = layoutInfo.visibleItemsInfo.lastOrNull() ?: return@runGuarded
        val hidden = last.offset + last.size - layoutInfo.viewportEndOffset
        if (hidden > 0) scrollBy(hidden.toFloat())
    }
}

/**
 * A message list that showed its end keeps showing it when it gets shorter: the soft keyboard opening, the window
 * shrinking. The list keeps its first row otherwise, which hides the newest messages. [followsEnd] is asked on each
 * size change: whether the list showed its end before, and that end is the present.
 */
@Composable
internal fun KeepEndOnResize(listState: LazyListState, followsEnd: () -> Boolean) {
    val follows by rememberUpdatedState(followsEnd)
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.viewportSize.height }.collect { if (follows()) listState.scrollToEnd() }
    }
}

/** Whether a message list is pinned to its end; the view sets it true when it jumps to the present. */
internal class PinnedToEndState {
    var pinnedToEnd by mutableStateOf(true)
}

@Composable
internal fun rememberPinnedToEndState(key: Any? = Unit): PinnedToEndState = remember(key) { PinnedToEndState() }

private data class WindowScrollSnapshot(
    val first: Int,
    val last: Int?,
    val total: Int,
    val canScrollForward: Boolean,
)

/**
 * The shared scroll/paging effects of a message window (chat and threads): keep the end in view when
 * pinned and at the present, report the pinned state, load pages near either edge, scroll to a jump
 * target once its row exists, and keep the end on resize.
 */
@Composable
internal fun MessageWindowScrollEffects(
    listState: LazyListState,
    rows: List<ChatGroup>,
    atPresent: Boolean,
    scrollTarget: MessageId?,
    pinned: PinnedToEndState,
    followKey: Any?,
    onLoadOlder: () -> Unit,
    onLoadNewer: () -> Unit,
    onScrolled: () -> Unit,
    key: Any? = Unit,
    followable: Boolean = true,
    onFollowed: () -> Unit = {},
    targetRow: (List<ChatGroup>, MessageId) -> Int? = { groups, target ->
        groups.indexOfFirst { group -> group.items.any { it.messageId == target } }.takeIf { it >= 0 }
    },
) {
    // Keyed on the end of the list: a page of older messages prepended by loadOlder must not pull the view down.
    LaunchedEffect(followKey, atPresent) {
        if (pinned.pinnedToEnd && atPresent && scrollTarget == null && followable) listState.scrollToEnd()
        onFollowed()
    }
    LaunchedEffect(listState, key) {
        snapshotFlow {
            val layout = listState.layoutInfo
            WindowScrollSnapshot(
                first = listState.firstVisibleItemIndex,
                last = layout.visibleItemsInfo.lastOrNull()?.index,
                total = layout.totalItemsCount,
                canScrollForward = listState.canScrollForward,
            )
        }.collectLatest { snapshot ->
            pinned.pinnedToEnd = !snapshot.canScrollForward
            if (snapshot.first < LOAD_MORE_THRESHOLD) onLoadOlder()
            if (pinned.pinnedToEnd || (snapshot.last != null && snapshot.last >= snapshot.total - LOAD_MORE_THRESHOLD)) {
                onLoadNewer()
            }
        }
    }
    KeepEndOnResize(listState) { pinned.pinnedToEnd && atPresent }
    // A jump to a message that is not loaded reloads the window first: wait until its row is in the list.
    LaunchedEffect(scrollTarget, rows) {
        val target = scrollTarget ?: return@LaunchedEffect
        val row = targetRow(rows, target) ?: return@LaunchedEffect
        runGuarded { listState.scrollToItem(row) }
        onScrolled()
    }
}
