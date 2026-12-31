package org.yapyap.wiring

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReleaseFeedAndroidTest {

    @Test
    fun platformNames_keepTheFlavor_andFollowTheProcessor() {
        assertEquals("android-play-arm64-v8a", releasePlatformOf("play", listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals("android-foss-x86_64", releasePlatformOf("foss", listOf("x86_64", "arm64-v8a")))
        assertNull(releasePlatformOf("foss", listOf("armeabi-v7a")))
    }
}
