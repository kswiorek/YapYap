package org.yapyap.gui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors

/** How far the highlight of an opened row reaches past its sides. */
private val HIGHLIGHT_OUTSET = 8.dp

/** The rows a search shows: those with every word of [query] in their title or description. A click on a row's text calls [onOpen]. */
class RowSearch(query: String, val onOpen: (OpenedRow) -> Unit) {
    private val words = query.split(' ').filter { it.isNotEmpty() }

    fun finds(title: String, description: String = ""): Boolean =
        words.all { title.contains(it, ignoreCase = true) || description.contains(it, ignoreCase = true) }
}

/** The row with [title] that was clicked in a search, where its [top] was in the window, in pixels. */
class OpenedRow(val title: String, val top: Float)

/** The search whose results the rows are drawn in; null on an ordinary pane, which draws all of them. */
val LocalRowSearch = compositionLocalOf<RowSearch?> { null }

/** Set by [NavPane] while it shows the row a search opened. */
internal val LocalOpenedRow = compositionLocalOf<OpenedRowPlace?> { null }

/** Scrolls a pane so that [row] is as high in the window as it was in the search, or as near as the pane's ends allow. */
internal class OpenedRowPlace(val row: OpenedRow, private val scroll: ScrollState) {
    var viewport: LayoutCoordinates? = null
    var content: LayoutCoordinates? = null
    private var settledFor: Pair<Float, Int>? = null

    /**
     * Follows the row while content that loads late moves it. The user's own scrolling changes neither the row's place in
     * the content nor the content's length, so it is left alone.
     */
    fun onPlaced(coordinates: LayoutCoordinates) {
        val viewport = viewport?.takeIf { it.isAttached } ?: return
        val content = content?.takeIf { it.isAttached } ?: return
        val inContent = content.localPositionOf(coordinates, Offset.Zero).y
        val place = inContent to scroll.maxValue
        if (place == settledFor) return
        settledFor = place
        val inViewport = row.top - viewport.positionInRoot().y
        scroll.dispatchRawDelta(inContent - inViewport - scroll.value)
    }
}

/**
 * A part of a settings pane that a search finds by [title] and [description]; a search that doesn't find it draws nothing.
 * [content] puts the modifier it is given on its texts: in a search a click there opens the row on its own pane, which
 * highlights it for a moment.
 */
@Composable
fun SearchableRow(
    title: String,
    modifier: Modifier = Modifier,
    description: String = "",
    content: @Composable (texts: Modifier) -> Unit,
) {
    val search = LocalRowSearch.current
    if (search != null && !search.finds(title, description)) return
    val opened = LocalOpenedRow.current?.takeIf { it.row.title == title }
    val place = remember { PlaceHolder() }
    val track = when {
        search != null -> Modifier.onGloballyPositioned { place.coordinates = it }
        opened != null -> Modifier.rowHighlight(yapColors.mentionRowBg).onGloballyPositioned(opened::onPlaced)
        else -> Modifier
    }
    val texts = if (search == null) Modifier else Modifier.yapClickable(YapLinkShape) {
        place.coordinates?.takeIf { it.isAttached }?.let { search.onOpen(OpenedRow(title, it.positionInRoot().y)) }
    }
    Column(modifier.then(track)) { content(texts) }
}

/** What a settings pane shows around its rows: headings, notes, gaps. A search leaves it out. */
@Composable
fun OutsideSearch(content: @Composable () -> Unit) {
    if (LocalRowSearch.current == null) content()
}

/** Where a row is; only a click reads it, so nothing recomposes as it moves. */
private class PlaceHolder {
    var coordinates: LayoutCoordinates? = null
}

private fun Modifier.rowHighlight(colour: Color): Modifier = drawBehind {
    val outset = HIGHLIGHT_OUTSET.toPx()
    drawRoundRect(
        colour,
        topLeft = Offset(-outset, 0f),
        size = Size(size.width + 2 * outset, size.height),
        cornerRadius = CornerRadius(YapRadius.sm.toPx()),
    )
}
