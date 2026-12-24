package org.yapyap.gui.prefs

import kotlin.test.Test
import kotlin.test.assertEquals

class UiPreferencesTest {
    private val chosen = PushPrefs(provider = PushProviderChoice.UNIFIED_PUSH, unifiedPushDistributor = "io.heckel.ntfy")

    private fun prefs(mode: BackgroundMode) =
        UiPreferences(notifications = NotificationPrefs(background = mode), push = chosen)

    @Test
    fun activePush_pushMode_isTheUsersChoice() {
        assertEquals(chosen, prefs(BackgroundMode.PUSH).activePush())
    }

    @Test
    fun activePush_periodicAndAlwaysOn_isOff_andKeepsTheRestOfTheChoice() {
        val off = chosen.copy(provider = PushProviderChoice.OFF)
        assertEquals(off, prefs(BackgroundMode.PERIODIC).activePush())
        assertEquals(off, prefs(BackgroundMode.ALWAYS_ON).activePush())
    }
}
