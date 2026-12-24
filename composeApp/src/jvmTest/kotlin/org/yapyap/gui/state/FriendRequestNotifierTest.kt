package org.yapyap.gui.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class FriendRequestNotifierTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val dm = RoomId(Uuid.random())
    private val relations = MutableStateFlow(Relations.EMPTY)
    private val prefs = MutableStateFlow(UiPreferences.DEFAULT)
    private val focused = MutableStateFlow(false)
    private val shown = Channel<Triple<RoomId, String, String>>(Channel.UNLIMITED)
    private var sounds = 0

    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

    private fun TestScope.start() {
        FriendRequestNotifier(
            scope = backgroundScope,
            relations = relations,
            accounts = MutableStateFlow(listOf(account(me, "Me", local = true), account(alice, "Alice"), account(bob, "Bob"))),
            prefs = prefs,
            watched = focused,
            directRoom = { dm },
            sink = object : NotificationSink {
                override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
                    assertEquals(NotificationKind.FRIEND_REQUEST, kind)
                    shown.trySend(Triple(roomId, content.title, content.body))
                }

                override fun clear(kind: NotificationKind, roomId: RoomId) = Unit
            },
            sound = NotificationSound { sounds++ },
        ).start()
        runCurrent()
    }

    private suspend fun next() = withContext(Dispatchers.Default) { withTimeout(10.seconds) { shown.receive() } }

    private suspend fun nothing() =
        assertNull(withContext(Dispatchers.Default) { withTimeoutOrNull(300.milliseconds) { shown.receive() } })

    @Test
    fun request_arrivingWhileRunning_notifiesWithTheRequesterAndItsDm() = runTest {
        start()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        runCurrent()
        val (room, _, body) = next()
        assertEquals(dm, room)
        assertTrue("Alice" in body, body)
        assertEquals(1, sounds)
    }

    @Test
    fun request_waitingAtStart_isNotNotified() = runTest {
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        start()
        nothing()
    }

    @Test
    fun request_alreadySeenInPending_isNotNotified() = runTest {
        prefs.value = prefs.value.copy(seenFriendRequests = mapOf("alice" to 10L))
        start()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        runCurrent()
        nothing()
    }

    @Test
    fun request_whileTheWindowHasFocus_isNotNotified() = runTest {
        focused.value = true
        start()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        runCurrent()
        nothing()
    }

    @Test
    fun request_withNotificationsOff_isNotNotified() = runTest {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(desktopNotifications = false))
        start()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        runCurrent()
        nothing()
    }

    @Test
    fun request_alreadyListed_isNotNotifiedAgainWhenAnotherArrives() = runTest {
        start()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10)))
        runCurrent()
        next()
        relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(10), bob to at(20)))
        runCurrent()
        assertTrue("Bob" in next().third)
        nothing()
    }

    @Test
    fun request_withinCooldownOfLocalDecline_isNotNotified() = runTest {
        start()
        relations.value = Relations.EMPTY.copy(
            incoming = mapOf(alice to at(10)),
            declined = mapOf(alice to Clock.System.now() - 1.days),
        )
        runCurrent()
        nothing()
    }
}
