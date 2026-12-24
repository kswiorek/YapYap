package org.yapyap.gui.session

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import org.yapyap.orchestrator.NodeMode
import org.yapyap.wiring.OrchestratorFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What the session says of its user, without a node: none is created before [YapSession.start]. */
class YapSessionTest {
    private class FakeInput : InputMonitor {
        val idle = MutableStateFlow(false)
        override val locked = MutableStateFlow(false)
        override fun idle(after: Duration): Flow<Boolean> = idle
    }

    private val input = FakeInput()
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
        withTimeout(5.seconds) { session.watched.first { !it } }
        input.locked.value = false
        withTimeout(5.seconds) { session.watched.first { it } }
        input.idle.value = true
        withTimeout(5.seconds) { session.watched.first { !it } }
        Unit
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
