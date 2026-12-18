package org.yapyap.gui.screens.managespace

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals

class BelowAnchorPositionProviderTest {
    private val window = IntSize(1000, 800)
    private val popup = IntSize(300, 240)

    // No measured window: the provider keeps to the one Compose reports.
    private fun place(anchor: IntRect, measured: IntSize = IntSize.Zero, reported: IntSize = window) =
        BelowAnchorPositionProvider(gapPx = 4, window = measured)
            .calculatePosition(anchor, reported, LayoutDirection.Ltr, popup)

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

    @Test
    fun calculatePosition_measuredWindowLargerThanReported_keepsToTheMeasuredOne() {
        // Wayland with display scaling reports half the window; the anchor is in the real window's pixels.
        val anchor = IntRect(1200, 900, 1500, 950)
        assertEquals(
            IntOffset(1200, 954),
            place(anchor, measured = IntSize(2000, 1600), reported = IntSize(1000, 800)),
        )
    }
}
