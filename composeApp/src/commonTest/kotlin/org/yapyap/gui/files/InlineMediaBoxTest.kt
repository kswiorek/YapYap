package org.yapyap.gui.files

import androidx.compose.ui.unit.dp
import org.yapyap.orchestrator.runtime.message.MediaSize
import kotlin.test.Test
import kotlin.test.assertEquals

class InlineMediaBoxTest {
    private val maxWidth = 400.dp
    private val maxHeight = 300.dp

    @Test
    fun reservedImageBox_smallImage_keepsNaturalSize() {
        val box = reservedImageBox(MediaSize(200, 100), density = 1f, maxWidth, maxHeight)

        assertEquals(200f, box.width.value, TOLERANCE)
        assertEquals(100f, box.height.value, TOLERANCE)
    }

    @Test
    fun reservedImageBox_wideImage_fitsTheWidthCap() {
        val box = reservedImageBox(MediaSize(1600, 800), density = 1f, maxWidth, maxHeight)

        assertEquals(400f, box.width.value, TOLERANCE)
        assertEquals(200f, box.height.value, TOLERANCE)
    }

    @Test
    fun reservedImageBox_tallImage_fitsTheHeightCap() {
        val box = reservedImageBox(MediaSize(1000, 3000), density = 1f, maxWidth, maxHeight)

        assertEquals(100f, box.width.value, TOLERANCE)
        assertEquals(300f, box.height.value, TOLERANCE)
    }

    @Test
    fun reservedImageBox_highDensity_countsPixelsAsDevicePixels() {
        val box = reservedImageBox(MediaSize(400, 200), density = 2f, maxWidth, maxHeight)

        assertEquals(200f, box.width.value, TOLERANCE)
        assertEquals(100f, box.height.value, TOLERANCE)
    }

    @Test
    fun aspect_isWidthOverHeight() {
        assertEquals(1.5f, MediaSize(300, 200).aspect(), TOLERANCE)
    }

    private companion object {
        const val TOLERANCE = 0.001f
    }
}
