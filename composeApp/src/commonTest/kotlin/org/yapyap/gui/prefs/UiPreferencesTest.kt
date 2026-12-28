package org.yapyap.gui.prefs

import org.yapyap.media.StreamLimit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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

    @Test
    fun decode_streamPriorityAndLimits_asSaved() {
        val voice = VoicePrefs(
            streamPriority = StreamPriority.MOTION,
            streamLimits = mapOf("alice" to ViewerLimit(ViewerSize.P720, data = ViewerData.KBPS_200)),
        )

        assertEquals(voice, UiPreferences.decode(UiPreferences(voice = voice).encode()).voice)
    }

    @Test
    fun streamLimit_nothingLimited_isNull() {
        assertNull(ViewerLimit.NONE.streamLimit())
        assertEquals(StreamLimit(maxFrameRate = 5), ViewerLimit(frameRate = ViewerFrameRate.FPS_5).streamLimit())
    }
}
