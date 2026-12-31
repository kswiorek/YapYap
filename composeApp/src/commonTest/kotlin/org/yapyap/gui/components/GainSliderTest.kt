package org.yapyap.gui.components

import kotlin.test.Test
import kotlin.test.assertEquals

class GainSliderTest {

    @Test
    fun gainAt_endsAndMiddle_areSilenceAsItCameAndTheMaximum() {
        for (max in listOf(2.0, 5.0, 10.0)) {
            assertEquals(listOf(0.0, 0.5, 1.0, max), listOf(0f, 0.25f, 0.5f, 1f).map { gainAt(it, max) })
        }
    }

    @Test
    fun gainPosition_everyWholePercent_leadsBackToIt() {
        for (percent in 0..1000) {
            assertEquals(percent / 100.0, gainAt(gainPosition(percent / 100.0, 10.0), 10.0))
        }
    }

    @Test
    fun gainPosition_aboveTheMaximum_isTheRightEnd() {
        assertEquals(1f, gainPosition(7.0, 2.0))
    }
}
