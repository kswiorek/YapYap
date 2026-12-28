package org.yapyap.gui.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopOsTest {

    @Test
    fun of_javasNames_areTheirSystems() {
        assertEquals(DesktopOs.Linux, DesktopOs.of("Linux"))
        assertEquals(DesktopOs.MacOs, DesktopOs.of("Mac OS X"))
        assertEquals(DesktopOs.Windows, DesktopOs.of("Windows 11"))
        assertEquals(DesktopOs.Other, DesktopOs.of("FreeBSD"))
    }

    @Test
    fun of_darwin_isNoWindows() {
        assertEquals(DesktopOs.MacOs, DesktopOs.of("Darwin"))
    }
}
