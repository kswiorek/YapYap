package org.yapyap.wiring

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReleaseFeedPlatformTest {

    @Test
    fun platformNames_matchTheReleasedPackages() {
        assertEquals("linux-x64", releasePlatformOf("Linux", "amd64"))
        assertEquals("windows-x64", releasePlatformOf("Windows 11", "amd64"))
        assertEquals("macos-arm64", releasePlatformOf("Mac OS X", "aarch64"))
        assertEquals("macos-x64", releasePlatformOf("Mac OS X", "x86_64"))
        assertNull(releasePlatformOf("Linux", "aarch64"))
    }
}
