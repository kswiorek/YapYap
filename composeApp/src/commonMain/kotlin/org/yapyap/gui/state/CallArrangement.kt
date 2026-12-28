package org.yapyap.gui.state

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** The shape of a tile, and of a video whose own shape is not known yet: width over height. */
const val TILE_SHAPE = 16f / 9f

/** A rectangle in dp. */
data class TileBox(val x: Float, val y: Float, val width: Float, val height: Float)

enum class TileScroll { NONE, VERTICAL, HORIZONTAL }

/**
 * Where a call's tiles go. [stage] is the large video, null without one. [list] is where the others show, and [tiles]
 * holds their boxes inside it in the given order; with a [scroll] they reach past it.
 */
data class TileArrangement(
    val stage: TileBox?,
    val list: TileBox,
    val tiles: List<TileBox>,
    val scroll: TileScroll,
) {
    /** How far the tiles reach, at least over all of [list]. */
    val contentWidth: Float get() = max(list.width, tiles.maxOfOrNull { it.x + it.width } ?: 0f)
    val contentHeight: Float get() = max(list.height, tiles.maxOfOrNull { it.y + it.height } ?: 0f)

    /** The tiles that lie wholly outside [list] once it is scrolled by [offset]: before its start, and after its end. */
    fun outOfView(offset: Float): Pair<List<Int>, List<Int>> = when (scroll) {
        TileScroll.NONE -> emptyList<Int>() to emptyList()
        TileScroll.VERTICAL -> tiles.indices.filter { tiles[it].y + tiles[it].height <= offset } to
                tiles.indices.filter { tiles[it].y >= offset + list.height }

        TileScroll.HORIZONTAL -> tiles.indices.filter { tiles[it].x + tiles[it].width <= offset } to
                tiles.indices.filter { tiles[it].x >= offset + list.width }
    }
}

/** The sizes tiles are arranged by, in dp: a tile with a video is never narrower than [normalWidth]. */
data class TileSizes(val normalWidth: Float, val gap: Float) {
    val normalHeight: Float get() = normalWidth / TILE_SHAPE

    companion object {
        val DESKTOP = TileSizes(normalWidth = 208f, gap = 12f)
        val COMPACT = TileSizes(normalWidth = 104f, gap = 8f)
    }
}

/** How low a tile without a video may get beside the large one: a row with a picture and a name. */
private const val ROW_HEIGHT = 64f

/** The tiles beside or below the large video grow into spare room up to this many times their normal size. */
private const val LARGEST_LANE_TILE = 1.8f

/** How much more area the large video must gain for the others to go below it rather than beside it. */
private const val BELOW_GAIN = 1.15f

/** Tiles beside or below the large video stand in at most this many columns or rows. */
private const val MAX_LANES = 2

/**
 * Arranges a call's tiles in an area of [width] by [height] (docs/modules/gui/12-call-screen.md): beside or below the
 * large video of shape [stageShape], or in an even grid when that is null. [videos] says of each other tile whether it
 * holds a video: such a tile keeps its shape and its normal size, the others shrink first, and what still does not fit
 * scrolls.
 */
fun arrangeTiles(
    videos: List<Boolean>,
    width: Float,
    height: Float,
    stageShape: Float?,
    sizes: TileSizes,
): TileArrangement {
    if (stageShape == null) return grid(videos.size, width, height, sizes)
    if (videos.isEmpty()) {
        val stage = fit(stageShape, width, height)
        return TileArrangement(
            stage.copy(x = (width - stage.width) / 2, y = (height - stage.height) / 2),
            TileBox(0f, 0f, 0f, 0f),
            emptyList(),
            TileScroll.NONE,
        )
    }
    val beside = fit(stageShape, width - sizes.normalWidth - sizes.gap, height)
    val below = fit(stageShape, width, height - sizes.normalHeight - sizes.gap)
    return if (below.width * below.height > beside.width * beside.height * BELOW_GAIN) {
        val lanes = lanes(videos, width, height - below.height - sizes.gap, Axis.ROWS, sizes)
        val top = (height - below.height - sizes.gap - lanes.across) / 2
        TileArrangement(
            stage = below.copy(x = (width - below.width) / 2, y = top),
            list = TileBox(0f, top + below.height + sizes.gap, width, lanes.across),
            tiles = lanes.boxes.map { TileBox(it.along, it.across, it.length, it.breadth) },
            scroll = if (lanes.overflows) TileScroll.HORIZONTAL else TileScroll.NONE,
        )
    } else {
        val lanes = lanes(videos, height, width - beside.width - sizes.gap, Axis.COLUMNS, sizes)
        val left = (width - beside.width - sizes.gap - lanes.across) / 2
        TileArrangement(
            stage = beside.copy(x = left, y = (height - beside.height) / 2),
            list = TileBox(left + beside.width + sizes.gap, 0f, lanes.across, height),
            tiles = lanes.boxes.map { TileBox(it.across, it.along, it.breadth, it.length) },
            scroll = if (lanes.overflows) TileScroll.VERTICAL else TileScroll.NONE,
        )
    }
}

private fun fit(shape: Float, width: Float, height: Float): TileBox {
    val fitted = min(width.coerceAtLeast(0f), height.coerceAtLeast(0f) * shape)
    return TileBox(0f, 0f, fitted, fitted / shape)
}

/** The number of columns that makes equal tiles largest; under the normal size they stay at it and scroll. */
private fun grid(count: Int, width: Float, height: Float, sizes: TileSizes): TileArrangement {
    val list = TileBox(0f, 0f, width, height)
    if (count == 0) return TileArrangement(null, list, emptyList(), TileScroll.NONE)
    val gap = sizes.gap
    fun widthIn(columns: Int): Float {
        val rows = rowsOf(count, columns)
        return min((width - gap * (columns - 1)) / columns, (height - gap * (rows - 1)) / rows * TILE_SHAPE)
    }
    val best = (1..count).maxBy(::widthIn)
    val fits = widthIn(best) >= min(sizes.normalWidth, width)
    val columns = if (fits) best else lanesIn(width, sizes.normalWidth, gap)
    val tileWidth = if (fits) widthIn(best) else (width - gap * (columns - 1)) / columns
    val tileHeight = tileWidth / TILE_SHAPE
    val rows = rowsOf(count, columns)
    val content = rows * tileHeight + gap * (rows - 1)
    val top = max(0f, (height - content) / 2)
    val tiles = List(count) { index ->
        val row = index / columns
        val inRow = if (row == rows - 1) count - row * columns else columns
        val left = (width - inRow * tileWidth - gap * (inRow - 1)) / 2
        TileBox(left + (index % columns) * (tileWidth + gap), top + row * (tileHeight + gap), tileWidth, tileHeight)
    }
    return TileArrangement(null, list, tiles, if (fits) TileScroll.NONE else TileScroll.VERTICAL)
}

private fun rowsOf(count: Int, columns: Int): Int = ceil(count / columns.toFloat()).toInt()

/** How many tiles [breadth] wide fit beside each other in [space], at least one. */
private fun lanesIn(space: Float, breadth: Float, gap: Float): Int = ((space + gap) / (breadth + gap)).toInt().coerceAtLeast(1)

/** Which way the tiles run: in columns beside the large video, or in rows below it. */
private enum class Axis { COLUMNS, ROWS }

/** A tile in lanes: [along] and [length] run with them, [across] and [breadth] over them. */
private class LaneBox(val along: Float, val across: Float, val length: Float, val breadth: Float)

private class Lanes(val boxes: List<LaneBox>, val across: Float, val overflows: Boolean)

/**
 * Tiles in one or two lanes [length] long, in a strip of [space] across. They are as large as the strip allows while all
 * fit at their full shape; if they cannot, they have the normal size, those without a video shrink along the lane, and
 * the rest overflows.
 */
private fun lanes(videos: List<Boolean>, length: Float, space: Float, axis: Axis, sizes: TileSizes): Lanes {
    val gap = sizes.gap
    val normal = if (axis == Axis.COLUMNS) sizes.normalWidth else sizes.normalHeight
    val stretch = if (axis == Axis.COLUMNS) 1 / TILE_SHAPE else TILE_SHAPE
    val most = min(MAX_LANES, lanesIn(space, normal, gap))
    fun breadthIn(count: Int): Float {
        val steps = rowsOf(videos.size, count)
        return minOf(
            (space - gap * (count - 1)) / count,
            (length - gap * (steps - 1)) / steps / stretch,
            normal * LARGEST_LANE_TILE,
        )
    }
    val roomy = (1..most).maxBy(::breadthIn)
    // A hair under the normal size is rounding, not a lack of room.
    val fits = breadthIn(roomy) >= normal - 0.01f
    val count = if (fits) roomy else most
    val breadth = if (fits) breadthIn(roomy) else normal
    val full = breadth * stretch
    val steps = videos.chunked(count)
    val shrinking = steps.count { true !in it }
    val left = length - gap * (steps.size - 1) - full * (steps.size - shrinking)
    val least = min(full, if (axis == Axis.COLUMNS) ROW_HEIGHT else breadth)
    val small = if (shrinking == 0) full else (left / shrinking).coerceIn(least, full)
    val total = gap * (steps.size - 1) + full * (steps.size - shrinking) + small * shrinking
    var along = max(0f, (length - total) / 2)
    val across = breadth * count + gap * (count - 1)
    val boxes = steps.flatMap { step ->
        val size = if (true in step) full else small
        val start = (across - breadth * step.size - gap * (step.size - 1)) / 2
        val here = along
        along += size + gap
        step.indices.map { LaneBox(here, start + it * (breadth + gap), size, breadth) }
    }
    return Lanes(boxes, across, overflows = total > length + 0.5f)
}
