package org.yapyap.gui.prefs

import kotlin.test.Test
import kotlin.test.assertEquals
import org.yapyap.media.AutoGain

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
    fun decode_awaySettingsOfAnEarlierVersion_areKept() {
        val saved = """{"notifications":{"sound":false,"awayAfterMinutes":10,"lockCountsAsAway":false}}"""
        val prefs = UiPreferences.decode(saved)
        assertEquals(AwayPrefs(awayAfterMinutes = 10, lockCountsAsAway = false), prefs.away)
        assertEquals(false, prefs.notifications.sound)

        val changed = prefs.copy(away = AwayPrefs(awayAfterMinutes = 5))
        assertEquals(changed, UiPreferences.decode(changed.encode()))
    }

    @Test
    fun decode_videoQualityAndData_asSaved() {
        for (limit in DATA_LIMITS + null) {
            val voice = VoicePrefs(
                streamResolution = StreamResolution.P360,
                streamFrameRate = StreamFrameRate.SOURCE,
                streamPriority = StreamPriority.MOTION,
                dataLimitMbps = limit,
            )

            assertEquals(voice, UiPreferences.decode(UiPreferences(voice = voice).encode()).voice)
        }
    }

    @Test
    fun decode_uploadLimitOfAnEarlierVersion_isTheDataLimit() {
        val voice = UiPreferences.decode("""{"voice":{"streamFrameRate":"15","uploadBudgetMbps":4}}""").voice

        assertEquals(VoicePrefs(streamFrameRate = StreamFrameRate.FPS_15, dataLimitMbps = 4.0), voice)
    }

    @Test
    fun enterSends_savedByAnEarlierVersion_onlyOnTheDesktop() {
        val chat = UiPreferences.decode("""{"chat":{"sendWithEnter":true}}""").chat

        assertEquals(true, chat.enterSends(touch = false))
        assertEquals(false, chat.enterSends(touch = true))
        assertEquals(true, chat.withEnterSends(touch = true, sends = true).enterSends(touch = true))
    }

    @Test
    fun megabytesPerHour_everyChoice_isARoundNumber() {
        assertEquals(listOf(50, 100, 200, 400, 1000, 2000, 4000, 8000), DATA_LIMITS.map(::megabytesPerHour))
    }

    @Test
    fun cameraFormat_qualityAboveTheCameras_keepsTheCameras() {
        assertEquals(CameraQuality.HD.format, VoicePrefs(streamFrameRate = StreamFrameRate.SOURCE).cameraFormat())
        assertEquals(CameraQuality.SD.format, VoicePrefs(cameraQuality = CameraQuality.SD).cameraFormat())
    }

    @Test
    fun autoGain_switchOfAnEarlierVersion_isOffOrNormal() {
        fun saved(on: Boolean) = UiPreferences.decode("""{"voice":{"autoGainControl":$on}}""").voice.autoGain()

        assertEquals(AutoGain.OFF, saved(false))
        assertEquals(AutoGain.NORMAL, saved(true))
    }

    @Test
    fun withAutoGain_everyChoice_isSaved() {
        AutoGain.entries.forEach { gain ->
            val saved = UiPreferences(voice = VoicePrefs().withAutoGain(gain)).encode()
            assertEquals(gain, UiPreferences.decode(saved).voice.audioOptions().autoGain)
        }
    }
}
