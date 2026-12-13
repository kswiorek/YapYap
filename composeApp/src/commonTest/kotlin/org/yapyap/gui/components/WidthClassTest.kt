package org.yapyap.gui.components

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class WidthClassTest {

    @Test
    fun of_belowMediumMin_isCompact() {
        assertEquals(WidthClass.Compact, WidthClass.of(360.dp))
        assertEquals(WidthClass.Compact, WidthClass.of(599.dp))
    }

    @Test
    fun of_fromMediumMinToBelowExpandedMin_isMedium() {
        assertEquals(WidthClass.Medium, WidthClass.of(600.dp))
        assertEquals(WidthClass.Medium, WidthClass.of(1023.dp))
    }

    @Test
    fun of_fromExpandedMinToBelowWideMin_isExpanded() {
        assertEquals(WidthClass.Expanded, WidthClass.of(1024.dp))
        assertEquals(WidthClass.Expanded, WidthClass.of(1149.dp))
    }

    @Test
    fun of_fromWideMin_isWide() {
        assertEquals(WidthClass.Wide, WidthClass.of(1150.dp))
        assertEquals(WidthClass.Wide, WidthClass.of(1280.dp))
    }
}
