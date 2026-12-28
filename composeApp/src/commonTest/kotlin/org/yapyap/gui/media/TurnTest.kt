package org.yapyap.gui.media

import kotlin.test.Test
import kotlin.test.assertEquals

class TurnTest {
    @Test
    fun next_fourTimes_comesBackEitherWay() {
        for (clockwise in listOf(true, false)) {
            val turns = generateSequence(Turn.None) { it.next(clockwise) }.take(5).map { it.degrees }.toList()

            assertEquals(if (clockwise) listOf(0f, 90f, 180f, 270f, 0f) else listOf(0f, 270f, 180f, 90f, 0f), turns)
        }
    }
}
