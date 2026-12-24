package org.yapyap

import java.awt.event.WindowEvent
import javax.swing.JFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowFocusTest {
    private val event = WindowEvent(JFrame(), WindowEvent.WINDOW_STATE_CHANGED)
    private val reported = mutableListOf<Boolean>()

    private fun focus(focused: Boolean = true, minimized: Boolean = false) =
        WindowFocus(focused, minimized) { reported += it }

    @Test
    fun start_reportsTheWindowAsItIs() {
        focus(focused = true)
        focus(focused = false)
        focus(focused = true, minimized = true)
        assertEquals(listOf(true, false, false), reported)
    }

    @Test
    fun focusLostAndGained_isFollowed() {
        val focus = focus()
        focus.windowLostFocus(event)
        assertFalse(reported.last())
        focus.windowGainedFocus(event)
        assertTrue(reported.last())
    }

    @Test
    fun minimized_withoutLosingFocus_isNotInFocus() {
        val focus = focus()
        focus.windowIconified(event)
        assertFalse(reported.last())
        focus.windowDeiconified(event)
        assertTrue(reported.last())
    }

    @Test
    fun restored_withoutFocus_isNotInFocus() {
        val focus = focus()
        focus.windowLostFocus(event)
        focus.windowIconified(event)
        focus.windowDeiconified(event)
        assertFalse(reported.last())
        focus.windowGainedFocus(event)
        assertTrue(reported.last())
    }
}
