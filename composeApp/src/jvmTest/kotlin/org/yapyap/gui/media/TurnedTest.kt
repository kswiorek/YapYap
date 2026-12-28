package org.yapyap.gui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import org.jetbrains.skia.Bitmap
import kotlin.test.Test
import kotlin.test.assertEquals

class TurnedTest {

    /** The colours in the corners (top left, top right, bottom left, bottom right) of a portrait box that content fills. */
    private fun corners(turn: Turn): List<Int> {
        val scene = ImageComposeScene(20, 40) {
            // Red on its left half and blue on its right one, as a phone's portrait video is stored on its side.
            Row(Modifier.turned(turn).fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight().background(Color.Red))
                Box(Modifier.weight(1f).fillMaxHeight().background(Color.Blue))
            }
        }
        val picture = Bitmap.makeFromImage(scene.render())
        scene.close()
        return listOf(1 to 1, 18 to 1, 1 to 38, 18 to 38).map { (x, y) -> picture.getColor(x, y) }
    }

    @Test
    fun turned_contentFillsItsParent_coversItWhicheverWayItIsTurned() {
        assertEquals(listOf(RED, BLUE, RED, BLUE), corners(Turn.None))
        assertEquals(listOf(RED, RED, BLUE, BLUE), corners(Turn.Quarter))
        assertEquals(listOf(BLUE, RED, BLUE, RED), corners(Turn.Half))
        assertEquals(listOf(BLUE, BLUE, RED, RED), corners(Turn.ThreeQuarters))
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val BLUE = 0xFF0000FF.toInt()
    }
}
