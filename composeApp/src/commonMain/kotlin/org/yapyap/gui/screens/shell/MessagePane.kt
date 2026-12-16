package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.gui.components.YapScrollbar
import org.yapyap.gui.theme.yapColors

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
