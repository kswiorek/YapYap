package org.yapyap.gui.desktop

import org.junit.Assume.assumeTrue
import org.yapyap.gui.platform.DesktopOs
import kotlin.test.Test
import kotlin.test.assertEquals

class SilentBalloonTest {
    private fun shown(text: String, room: Int): String {
        val target = CharArray(room) { 'x' }
        putText(target, text)
        return String(target).substringBefore('\u0000')
    }

    @Test
    fun putText_cutsWhatDoesNotFitWithItsEnd() {
        assertEquals("abc", shown("abc", 4))
        assertEquals("abc", shown("abcd", 4))
        assertEquals("ab", shown("ab\uD83D\uDE00", 4))
    }

    /** The structure's size tells Windows its version, so a wrong one is refused or misread. */
    @Test
    fun notifyIconData_hasWindowsSize() {
        assumeTrue(DesktopOs.current == DesktopOs.Windows)
        assertEquals(976, NotifyIconData().size())
    }
}
