package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.friend.Relations

class FriendRequestNotifierTest {

    private fun TestScope.fixture() = FriendRequestFixture(this)

    private fun FriendRequestFixture.assertNotNotified() {
        assertEquals(emptyList(), roomsAsked)
        assertEquals(emptyList(), sink.shown)
    }

    @Test
    fun request_waitingAtStart_isNotNotified() = runTest {
        val f = fixture()
        f.relations.value = Relations.EMPTY.copy(incoming = mapOf(f.alice to Instant.fromEpochMilliseconds(10)))
        f.start()
        f.assertNotNotified()
    }

    @Test
    fun request_alreadySeenInPending_isNotNotified() = runTest {
        val f = fixture()
        f.settings.change { it.copy(seenFriendRequests = mapOf(f.alice to Instant.fromEpochMilliseconds(10))) }
        f.start()
        f.receive(f.alice to 10)
        f.assertNotNotified()
    }

    @Test
    fun request_beforeTheSettingsAreRead_waitsForThem() = runTest {
        val f = fixture()
        val read = f.settings.now.copy(seenFriendRequests = mapOf(f.alice to Instant.fromEpochMilliseconds(10)))
        f.settings.settings.value = null
        f.start()
        f.receive(f.alice to 10)
        f.settings.settings.value = read
        f.assertNotNotified()
    }

    @Test
    fun request_whileTheWindowHasFocus_isNotNotified() = runTest {
        val f = fixture()
        f.watched.value = true
        f.start()
        f.receive(f.alice to 10)
        f.assertNotNotified()
    }

    @Test
    fun request_withNotificationsOff_isNotNotified() = runTest {
        val f = fixture()
        f.prefs.value = f.prefs.value.copy(notifications = f.prefs.value.notifications.copy(desktopNotifications = false))
        f.start()
        f.receive(f.alice to 10)
        f.assertNotNotified()
    }

    @Test
    fun request_doNotDisturb_isNotNotified() = runTest {
        val f = fixture()
        f.prefs.value = f.prefs.value.copy(notifications = f.prefs.value.notifications.copy(doNotDisturb = true))
        f.start()
        f.receive(f.alice to 10)
        f.assertNotNotified()
    }

    @Test
    fun request_withinCooldownOfLocalDecline_isNotNotified() = runTest {
        val f = fixture()
        f.start()
        f.relations.value = Relations.EMPTY.copy(
            incoming = mapOf(f.alice to Instant.fromEpochMilliseconds(10)),
            declined = mapOf(f.alice to Clock.System.now() - 1.days),
        )
        runCurrent()
        f.assertNotNotified()
    }
}
