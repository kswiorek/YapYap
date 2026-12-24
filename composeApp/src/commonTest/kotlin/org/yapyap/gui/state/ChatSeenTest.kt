package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatSeenTest {
    @Test
    fun seesNewest_needsEveryCondition() {
        assertTrue(sees())
        assertFalse(sees(inView = false))
        assertFalse(sees(atPresent = false))
        assertFalse(sees(pinnedToEnd = false))
        assertFalse(sees(laidOut = false))
        assertFalse(sees(jumping = true))
    }

    private fun sees(
        inView: Boolean = true,
        atPresent: Boolean = true,
        pinnedToEnd: Boolean = true,
        laidOut: Boolean = true,
        jumping: Boolean = false,
    ) = seesNewest(inView, atPresent, pinnedToEnd, laidOut, jumping)
}
