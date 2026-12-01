package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class RowHeightsTest {
    private val hold = 300.milliseconds

    /** One row whose content is [contentHeight] dp tall, composed while [shown]; [rowHeight] is what the list sees. */
    private inner class Row {
        val heights = RowHeights()
        var shown by mutableStateOf(true)
        var contentHeight by mutableStateOf(300)
        var rowHeight = -1
        val scene = ImageComposeScene(400, 1000, Density(1f), coroutineContext = Dispatchers.Main) {
            if (shown) {
                Box(Modifier.onSizeChanged { rowHeight = it.height }.holdRowHeight("row", heights, hold)) {
                    Box(Modifier.fillMaxWidth().height(contentHeight.dp))
                }
            }
        }
        private val start = System.nanoTime()

        suspend fun settle(times: Int = 3) = repeat(times) {
            scene.render(System.nanoTime() - start)
            delay(20)
        }
    }

    @Test
    fun holdRowHeight_firstComposition_followsTheContent() = runBlocking {
        withContext(Dispatchers.Main) {
            val row = Row().apply { contentHeight = 50 }
            row.settle()
            assertEquals(50, row.rowHeight)
            row.scene.close()
        }
    }

    @Test
    fun holdRowHeight_composedAgainWhileLoading_keepsItsLastHeight() = runBlocking {
        withContext(Dispatchers.Main) {
            val row = Row()
            row.settle()
            row.shown = false
            row.settle()
            row.contentHeight = 50
            row.shown = true
            row.settle()
            assertEquals(300, row.rowHeight)

            row.contentHeight = 300
            row.settle()
            assertEquals(300, row.rowHeight)
            row.scene.close()
        }
    }

    @Test
    fun holdRowHeight_contentCaughtUp_followsItWhenItShrinks() = runBlocking {
        withContext(Dispatchers.Main) {
            val row = Row()
            row.settle()
            row.shown = false
            row.settle()
            row.shown = true
            row.settle()
            row.contentHeight = 80
            row.settle()
            assertEquals(80, row.rowHeight)
            row.scene.close()
        }
    }

    @Test
    fun holdRowHeight_contentStaysShort_shrinksOnceTheHoldEnds() = runBlocking {
        withContext(Dispatchers.Main) {
            val row = Row()
            row.settle()
            row.shown = false
            row.settle()
            row.contentHeight = 50
            row.shown = true
            row.settle()
            assertEquals(300, row.rowHeight)

            delay(hold * 2)
            row.settle()
            assertEquals(50, row.rowHeight)
            row.scene.close()
        }
    }
}
