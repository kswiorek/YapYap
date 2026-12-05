package org.yapyap.gui.platform

import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PortalPushToTalkTest {

    @Test
    fun xdgTrigger_lettersDigitsAndFunctionKeys_areXkbNames() {
        assertEquals("v", PortalPushToTalk.xdgTrigger(KeyEvent.VK_V))
        assertEquals("7", PortalPushToTalk.xdgTrigger(KeyEvent.VK_7))
        assertEquals("F12", PortalPushToTalk.xdgTrigger(KeyEvent.VK_F12))
        assertEquals("F13", PortalPushToTalk.xdgTrigger(KeyEvent.VK_F13))
        assertEquals("grave", PortalPushToTalk.xdgTrigger(KeyEvent.VK_BACK_QUOTE))
        assertEquals("Caps_Lock", PortalPushToTalk.xdgTrigger(KeyEvent.VK_CAPS_LOCK))
    }

    @Test
    fun xdgTrigger_keyWithoutAName_isNull() {
        assertNull(PortalPushToTalk.xdgTrigger(KeyEvent.VK_SHIFT))
    }
}
