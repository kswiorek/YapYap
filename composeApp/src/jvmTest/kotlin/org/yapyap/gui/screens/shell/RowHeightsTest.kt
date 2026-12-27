package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene

class RowHeightsTest {
    private val hold = 300.milliseconds

    /** One row whose content is [contentHeight] dp tall, composed while [shown]; [rowHeight] is what the list sees. */
    private inner class Row {
        val heights = RowHeights()
        var shown by mutableStateOf(true)
        var contentHeight by mutableStateOf(300)
        var rowHeight = -1
    }

    private fun rowTest(block: suspend Row.(TestScene) -> Unit) = runTest {
        val row = Row()
        TestScene(this, 400, 1000) {
            if (row.shown) {
                Box(Modifier.onSizeChanged { row.rowHeight = it.height }.holdRowHeight("row", row.heights, hold)) {
                    Box(Modifier.fillMaxWidth().height(row.contentHeight.dp))
                }
            }
        }.use { row.block(it) }
    }

    @Test
    fun holdRowHeight_firstComposition_followsTheContent() = rowTest { scene ->
        contentHeight = 50
        scene.settle()
        assertEquals(50, rowHeight)
    }

    @Test
    fun holdRowHeight_composedAgainWhileLoading_keepsItsLastHeight() = rowTest { scene ->
        scene.settle()
        shown = false
        scene.settle()
        contentHeight = 50
        shown = true
        scene.settle()
        assertEquals(300, rowHeight)

        contentHeight = 300
        scene.settle()
        assertEquals(300, rowHeight)
    }

    @Test
    fun holdRowHeight_contentCaughtUp_followsItWhenItShrinks() = rowTest { scene ->
        scene.settle()
        shown = false
        scene.settle()
        shown = true
        scene.settle()
        contentHeight = 80
        scene.settle()
        assertEquals(80, rowHeight)
    }

    @Test
    fun holdRowHeight_contentStaysShort_shrinksOnceTheHoldEnds() = rowTest { scene ->
        scene.settle()
        shown = false
        scene.settle()
        contentHeight = 50
        shown = true
        scene.settle()
        assertEquals(300, rowHeight)

        delay(hold)
        scene.settle()
        assertEquals(50, rowHeight)
    }
}
