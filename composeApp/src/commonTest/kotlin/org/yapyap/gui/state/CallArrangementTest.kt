package org.yapyap.gui.state

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CallArrangementTest {
    private val sizes = TileSizes.DESKTOP

    private fun people(videos: Int, others: Int) = List(videos) { true } + List(others) { false }

    @Test
    fun arrangeTiles_noStage_fillsAGridWithEqualTiles() {
        val arrangement = arrangeTiles(people(1, 3), 1200f, 700f, stageShape = null, sizes)

        assertNull(arrangement.stage)
        assertEquals(TileScroll.NONE, arrangement.scroll)
        assertEquals(1, arrangement.tiles.map { it.width }.toSet().size)
        assertEquals(2, arrangement.tiles.map { it.y }.toSet().size)
    }

    @Test
    fun arrangeTiles_crowdedGrid_keepsNormalSizeAndScrolls() {
        val arrangement = arrangeTiles(people(0, 40), 700f, 400f, stageShape = null, sizes)

        assertEquals(TileScroll.VERTICAL, arrangement.scroll)
        assertTrue(arrangement.tiles.all { it.width >= sizes.normalWidth })
    }

    @Test
    fun arrangeTiles_wideAreaAndStage_putsPeopleInOneColumnBeside() {
        val arrangement = arrangeTiles(people(1, 2), 1400f, 640f, TILE_SHAPE, sizes)

        val stage = assertNotNull(arrangement.stage)
        assertTrue(arrangement.list.x >= stage.x + stage.width)
        assertEquals(1, arrangement.tiles.map { it.x }.toSet().size)
    }

    @Test
    fun arrangeTiles_uprightStage_givesPeopleTwoColumns() {
        val arrangement = arrangeTiles(people(2, 4), 1200f, 700f, stageShape = 0.5f, sizes)

        assertEquals(700f, assertNotNull(arrangement.stage).height, 0.1f)
        assertEquals(2, arrangement.tiles.map { it.x }.toSet().size)
        assertEquals(TileScroll.NONE, arrangement.scroll)
    }

    @Test
    fun arrangeTiles_uprightPhone_putsPeopleBelowTheStage() {
        val arrangement = arrangeTiles(people(1, 2), 344f, 520f, TILE_SHAPE, TileSizes.COMPACT)

        val stage = assertNotNull(arrangement.stage)
        assertEquals(344f, stage.width, 0.1f)
        assertTrue(arrangement.list.y >= stage.y + stage.height)
    }

    @Test
    fun arrangeTiles_tooManyBeside_shrinksOnlyThoseWithoutVideo() {
        val videos = people(2, 5)
        val arrangement = arrangeTiles(videos, 1500f, 700f, TILE_SHAPE, sizes)

        assertEquals(TileScroll.NONE, arrangement.scroll)
        arrangement.tiles.forEachIndexed { index, box ->
            if (videos[index]) {
                assertEquals(TILE_SHAPE, box.width / box.height, 0.01f)
            } else {
                assertTrue(box.height < sizes.normalHeight && box.height >= 64f)
            }
        }
    }

    @Test
    fun arrangeTiles_farTooManyBeside_stopsShrinkingAndScrolls() {
        val arrangement = arrangeTiles(people(4, 12), 1500f, 700f, TILE_SHAPE, sizes)

        assertEquals(TileScroll.VERTICAL, arrangement.scroll)
        assertEquals(64f, arrangement.tiles.last().height, 0.01f)
        val (before, after) = arrangement.outOfView(offset = 0f)
        assertTrue(before.isEmpty() && 15 in after)
        assertTrue(0 in arrangement.outOfView(offset = 700f).first)
    }

    @Test
    fun arrangeTiles_tooManyBelow_squaresThemAndScrollsSideways() {
        val arrangement = arrangeTiles(people(2, 20), 344f, 300f, TILE_SHAPE, TileSizes.COMPACT)

        assertEquals(TileScroll.HORIZONTAL, arrangement.scroll)
        val last = arrangement.tiles.last()
        assertEquals(last.height, last.width, 0.01f)
    }

    @Test
    fun arrangeTiles_stageAlone_isCentred() {
        val stage = assertNotNull(arrangeTiles(emptyList(), 1000f, 1000f, 2f, sizes).stage)

        assertEquals(TileBox(0f, 250f, 1000f, 500f), stage)
    }

    @Test
    fun arrangeTiles_anyArea_neverOverlapsNorLeavesIt() {
        val random = Random(7)
        repeat(3000) {
            val compact = random.nextBoolean()
            val width = random.nextInt(300, 2000).toFloat()
            val height = random.nextInt(250, 1300).toFloat()
            val shape = listOf(null, 0.46f, 1f, 4f / 3, TILE_SHAPE, 2.4f).random(random)
            val videos = people(random.nextInt(0, 6), random.nextInt(0, 12))
            val used = if (compact) TileSizes.COMPACT else TileSizes.DESKTOP
            val arrangement = arrangeTiles(videos, width, height, shape, used)
            val case = "$width x $height, stage $shape, $videos, $used: $arrangement"

            assertEquals(videos.size, arrangement.tiles.size, case)
            assertTrue(within(arrangement.list, width, height), case)
            arrangement.stage?.let { stage ->
                assertTrue(within(stage, width, height), case)
                assertTrue(stage.width > 0f, case)
                if (videos.isNotEmpty()) assertTrue(apart(stage, arrangement.list), case)
            }
            arrangement.tiles.forEachIndexed { index, box ->
                val across = arrangement.scroll != TileScroll.HORIZONTAL
                val down = arrangement.scroll != TileScroll.VERTICAL
                assertTrue(box.x >= -0.6f && box.y >= -0.6f, case)
                if (across) assertTrue(box.x + box.width <= arrangement.list.width + 0.6f, case)
                if (down) assertTrue(box.y + box.height <= arrangement.list.height + 0.6f, case)
                arrangement.tiles.drop(index + 1).forEach { assertTrue(apart(box, it), case) }
            }
        }
    }

    private fun within(box: TileBox, width: Float, height: Float) =
        box.x >= -0.6f && box.y >= -0.6f && box.x + box.width <= width + 0.6f && box.y + box.height <= height + 0.6f

    private fun apart(a: TileBox, b: TileBox) =
        a.x + a.width <= b.x + 0.6f || b.x + b.width <= a.x + 0.6f ||
                a.y + a.height <= b.y + 0.6f || b.y + b.height <= a.y + 0.6f
}
