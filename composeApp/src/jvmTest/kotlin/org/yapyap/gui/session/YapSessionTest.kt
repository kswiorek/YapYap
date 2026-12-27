package org.yapyap.gui.session

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import org.yapyap.gui.state.awaitSignal
import org.yapyap.orchestrator.NodeMode
import org.yapyap.wiring.OrchestratorFactory

/** What the session says of its user, without a node: none is created before [YapSession.start]. */
class YapSessionTest {
    private val input = FakeInputMonitor()
    private val sessions = mutableListOf<YapSession>()

    private fun session(monitor: InputMonitor?): YapSession {
        val directory = Path("unused-session-test")
        return YapSession(
            OrchestratorFactory(directory, NodeMode.FULL_CLIENT),
            directory,
            inputMonitor = monitor,
            readPrefs = { null },
            writePrefs = {},
        ).also { sessions += it }
    }

    @AfterTest
    fun endSessions() = sessions.forEach { it.scope.cancel() }

    @Test
    fun watched_desktopUserGoesAwayAndComesBack_followsWithTheWindowFocused() = runBlocking {
        val session = session(input)
        assertTrue(session.onDesktop)
        assertTrue(session.watched.value)
        input.locked.value = true
        awaitSignal { session.watched.first { !it } }
        input.locked.value = false
        awaitSignal { session.watched.first { it } }
        input.idleFor.value = 1.hours
        assertFalse(awaitSignal { session.watched.first { !it } })
    }

    @Test
    fun setWokenByPush_onScreen_isIgnored_andOpeningTheAppEndsIt() {
        val session = session(monitor = null)
        assertFalse(session.onDesktop)
        session.setWokenByPush(true)
        assertFalse(session.wokenByPush.value)
        session.setWindowFocused(false)
        session.setWokenByPush(true)
        assertTrue(session.wokenByPush.value)
        session.setWindowFocused(true)
        assertFalse(session.wokenByPush.value)
    }
}
