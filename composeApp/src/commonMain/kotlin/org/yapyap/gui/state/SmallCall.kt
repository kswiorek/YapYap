package org.yapyap.gui.state

import kotlinx.serialization.Serializable
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.SourceKind
import kotlin.math.sqrt

/**
 * The one video of [tiles] that goes on in a small window while the call's view does not show: the large one, else a
 * watched screen, else the camera of [talker], else anybody's, and our own last. Null where the call shows no video here.
 */
fun smallVideo(
    tiles: List<CallTile>,
    focused: CallVideoKey?,
    talker: AccountId?,
    localId: AccountId?,
): CallVideoKey? {
    val videos = tiles.filter { it.video }.mapNotNull { it.videoKey }
    return videos.firstOrNull { it == focused }
        ?: videos.firstOrNull { it.kind == SourceKind.SCREEN }
        ?: videos.firstOrNull { it.account == talker }
        ?: videos.firstOrNull { it.account != localId }
        ?: videos.firstOrNull()
}

/**
 * Where the small window is, as parts of the way from the left ([x]) and from the top ([y]) it can go, so that it stays
 * inside a window of any size.
 */
@Serializable
data class SmallCallSpot(val x: Float = 1f, val y: Float = 0.15f) {
    /** Dragged by [dx] and [dy], in a window that leaves it [freeWidth] and [freeHeight] to move. */
    fun moved(dx: Float, dy: Float, freeWidth: Float, freeHeight: Float): SmallCallSpot = SmallCallSpot(
        x = if (freeWidth > 0f) (x + dx / freeWidth).coerceIn(0f, 1f) else x,
        y = if (freeHeight > 0f) (y + dy / freeHeight).coerceIn(0f, 1f) else y,
    )
}

/** The shapes the small window takes; a video outside them gets black borders. */
private val SMALL_SHAPES = 9f / 16..21f / 9

/** Width and height, in dp, of the small window for a video of [shape]: the same [area] whichever way it is turned. */
fun smallCallSize(shape: Float, area: Float): Pair<Float, Float> {
    val width = sqrt(area * shape.coerceIn(SMALL_SHAPES))
    return width to area / width
}
