package org.yapyap.gui.session

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WakeNewsTest {
    private val news = WakeNews()

    @Test
    fun onWake_offScreen_isNewsUntilTheUserSeesIt() {
        news.onWake(onScreen = false)
        assertTrue(news.woken.value)
        news.onSeen()
        assertFalse(news.woken.value)
    }

    @Test
    fun onWake_onScreen_isNoNews() {
        news.onWake(onScreen = true)
        assertFalse(news.woken.value)
    }

    @Test
    fun onBoot_newRun_forgetsAnEarlierRunsWake() {
        news.onWake(onScreen = false)
        news.onBoot(forWake = false, up = false, onScreen = false)
        assertFalse(news.woken.value)
    }

    @Test
    fun onBoot_nodeIsUp_keepsTheWakeOfThatRun() {
        news.onWake(onScreen = false)
        news.onBoot(forWake = false, up = true, onScreen = false)
        assertTrue(news.woken.value)
    }

    @Test
    fun onBoot_forAWake_isNewsWhetherTheNodeWasUpOrNot() {
        news.onBoot(forWake = true, up = false, onScreen = false)
        assertTrue(news.woken.value)
        news.onSeen()
        news.onBoot(forWake = true, up = true, onScreen = false)
        assertTrue(news.woken.value)
    }
}
