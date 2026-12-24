package org.yapyap.gui.session

import kotlinx.coroutines.flow.MutableStateFlow
import org.yapyap.orchestrator.OrchestratorState
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WakeNewsTest {
    private val onScreen = MutableStateFlow(false)
    private val news = WakeNews(onScreen)

    @Test
    fun onWake_offScreen_isNewsUntilTheUserSeesIt() {
        news.onWake()
        assertTrue(news.woken.value)
        news.onSeen()
        assertFalse(news.woken.value)
    }

    @Test
    fun onWake_onScreen_isNoNews() {
        onScreen.value = true
        news.onWake()
        assertFalse(news.woken.value)
    }

    @Test
    fun onBoot_newRun_forgetsAnEarlierRunsWake() {
        for (state in listOf(OrchestratorState.Created, OrchestratorState.Stopped)) {
            news.onWake()
            news.onBoot(forWake = false, state)
            assertFalse(news.woken.value)
        }
    }

    @Test
    fun onBoot_nodeIsUpOrOnItsWay_keepsTheWakeOfThatRun() {
        news.onWake()
        for (state in listOf(OrchestratorState.Starting, OrchestratorState.Running)) {
            news.onBoot(forWake = false, state)
            assertTrue(news.woken.value)
        }
    }

    @Test
    fun onBoot_forAWake_isNewsWhetherTheNodeWasUpOrNot() {
        for (state in listOf(OrchestratorState.Stopped, OrchestratorState.Running)) {
            news.onSeen()
            news.onBoot(forWake = true, state)
            assertTrue(news.woken.value)
        }
    }
}
