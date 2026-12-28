package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals

class RotateBgraTest {
    // 3 × 2:  1 2 3
    //         4 5 6
    private val picture = pixels(1, 2, 3, 4, 5, 6)

    @Test
    fun rotateBgra_quarterTurn_firstRowBecomesLastColumn() = assertEquals(listOf(4, 1, 5, 2, 6, 3), turned(90))

    @Test
    fun rotateBgra_halfTurn_reversesThePixels() = assertEquals(listOf(6, 5, 4, 3, 2, 1), turned(180))

    @Test
    fun rotateBgra_threeQuarterTurn_firstRowBecomesFirstColumn() = assertEquals(listOf(3, 6, 2, 5, 1, 4), turned(270))

    private fun turned(rotation: Int): List<Int> {
        val into = ByteArray(picture.size)
        rotateBgra(picture, width = 3, height = 2, rotation, into)
        return into.toList().chunked(4).map { pixel -> pixel.distinct().single().toInt() }
    }

    private fun pixels(vararg values: Int) = ByteArray(values.size * 4) { values[it / 4].toByte() }
}
