package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TurnPixelsTest {

    /** A picture 3 wide and 2 high, each pixel its letter in all 4 bytes: "abc" over "def". */
    private fun turned(degrees: Int): String {
        val from = "abcdef".flatMap { pixel -> List(4) { pixel.code.toByte() } }.toByteArray()
        val into = ByteArray(from.size)
        turnPixels(from, width = 3, height = 2, degrees, into)
        return into.toList().chunked(4).map { it.distinct().single().toInt().toChar() }.joinToString("")
    }

    @Test
    fun turnPixels_quarterTurns_goClockwise() {
        assertEquals("abcdef", turned(0))
        assertEquals("daebfc", turned(90))
        assertEquals("fedcba", turned(180))
        assertEquals("cfbead", turned(270))
    }

    @Test
    fun turnPixels_notAQuarter_isRefused() {
        assertFailsWith<IllegalArgumentException> { turned(45) }
    }
}
