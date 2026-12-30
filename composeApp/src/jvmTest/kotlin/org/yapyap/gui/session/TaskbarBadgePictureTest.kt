package org.yapyap.gui.session

import java.awt.Color
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TaskbarBadgePictureTest {
    @Test
    fun badgePicture_none_isNoPicture() {
        assertNull(badgePicture(TaskbarBadgeState.None))
    }

    @Test
    fun badgePicture_dot_isADiscWithoutANumber() {
        val dot = assertNotNull(badgePicture(TaskbarBadgeState.Dot))

        assertEquals(0, Color(dot.getRGB(0, 0), true).alpha)
        assertEquals(0, whitePixels(dot))
    }

    @Test
    fun badgePicture_count_showsTheNumber_andNinetyNineAtMost() {
        val hundreds = assertNotNull(badgePicture(TaskbarBadgeState.Count(300)))
        val most = assertNotNull(badgePicture(TaskbarBadgeState.Count(99)))

        assertTrue(whitePixels(most) > 0)
        assertEquals(whitePixels(most), whitePixels(hundreds))
    }

    private fun whitePixels(picture: BufferedImage): Int =
        (0 until picture.height).sumOf { y -> (0 until picture.width).count { x -> picture.getRGB(x, y) == Color.WHITE.rgb } }
}
