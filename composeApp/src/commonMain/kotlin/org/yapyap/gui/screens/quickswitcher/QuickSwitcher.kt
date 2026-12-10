package org.yapyap.gui.screens.quickswitcher

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.isConfirmKeyPress
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.switcher_hint
import yapyap.composeapp.generated.resources.switcher_title

private const val RECENT_ROOM_COUNT = 5
private const val SEARCH_RESULT_COUNT = 10
private val SWITCHER_MAX_WIDTH = 680.dp
private val RESULT_LIST_MAX_HEIGHT = 240.dp

/** Jump-to-room overlay: recent rooms until a query is typed, then title matches; arrows and Enter pick. */
@Composable
fun QuickSwitcher(
    items: List<RoomListItem>,
    onOpen: (RoomId) -> Unit,
    onClose: () -> Unit,
) {
    val colors = yapColors
    var query by remember { mutableStateOf("") }
    var requestedIndex by remember { mutableStateOf(0) }
    val filtered = remember(items, query) {
        val openable = items.filter { it.openable }
        if (query.isBlank()) openable.take(RECENT_ROOM_COUNT)
        else openable.filter { it.title.contains(query, ignoreCase = true) }.take(SEARCH_RESULT_COUNT)
    }
    // The list can shrink under the cursor when rooms change; never point past its end.
    val index = requestedIndex.coerceIn(0, (filtered.size - 1).coerceAtLeast(0))
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { searchFocus.requestFocus() }
    ScrimOverlay(onDismiss = onClose, maxContentWidth = SWITCHER_MAX_WIDTH) {
        YapDialogCard(
            Modifier.onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when {
                    ev.key == Key.DirectionDown -> {
                        requestedIndex = (index + 1).coerceAtMost(filtered.size - 1); true
                    }

                    ev.key == Key.DirectionUp -> {
                        requestedIndex = (index - 1).coerceAtLeast(0); true
                    }

                    isConfirmKeyPress(ev.key) -> {
                        filtered.getOrNull(index)?.let { onOpen(it.details.roomId) }; true
                    }

                    else -> false
                }
            },
        ) {
            BasicText(
                stringResource(Res.string.switcher_title),
                style = yapType.bodyMd.copy(color = colors.textDefault),
            )
            YapTextField(
                query,
                { query = it; requestedIndex = 0 },
                placeholder = stringResource(Res.string.switcher_hint),
                modifier = Modifier.padding(top = 8.dp).focusRequester(searchFocus),
            )
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = RESULT_LIST_MAX_HEIGHT).padding(top = 8.dp)) {
                itemsIndexed(filtered, key = { _, it -> roomKey(it.details.roomId) }) { i, item ->
                    BasicText(
                        item.title,
                        style = yapType.bodyMd.copy(
                            color = if (i == index) colors.textStrong else colors.textSubtle,
                        ),
                        modifier = Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(YapRadius.sm))
                            .background(if (i == index) colors.modActive else Color.Transparent)
                            .clickable { onOpen(item.details.roomId) }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                    )
                }
            }
        }
    }
}
