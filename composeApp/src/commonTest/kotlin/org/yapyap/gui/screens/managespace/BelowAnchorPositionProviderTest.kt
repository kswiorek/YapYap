package org.yapyap.gui.screens.managespace

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals

class BelowAnchorPositionProviderTest {
    private val window = IntSize(1000, 800)
    private val provider = BelowAnchorPositionProvider(gapPx = 4, window = window)
    private val popup = IntSize(300, 240)

    private fun place(anchor: IntRect) = provider.calculatePosition(anchor, window, LayoutDirection.Ltr, popup)

    @Test
    fun calculatePosition_roomBelow_sitsUnderTheAnchor() {
        assertEquals(IntOffset(100, 154), place(IntRect(100, 100, 400, 150)))
    }

    @Test
    fun calculatePosition_noRoomBelow_flipsAboveTheAnchor() {
        assertEquals(IntOffset(100, 506), place(IntRect(100, 750, 400, 800)))
    }

    @Test
    fun calculatePosition_nearTheRightEdge_staysInsideTheWindow() {
        assertEquals(IntOffset(700, 154), place(IntRect(900, 100, 1000, 150)))
    }
}
