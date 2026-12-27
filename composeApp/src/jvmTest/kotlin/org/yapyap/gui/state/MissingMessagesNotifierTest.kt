package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.room
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MissingMessagesNotifierTest {
    private val dm = item(room(name = "Room", type = RoomType.DIRECT))
    private val group = item(room(name = "Room"))
    private val dmId = dm.details.roomId
    private val groupId = group.details.roomId
    private val messaging = FakeMessagingService()
    private val watched = MutableStateFlow(false)
    private val activeElsewhere = MutableStateFlow(false)
    private val woken = MutableStateFlow(false)
    private val prefs = memoryPrefs(CoroutineScope(Dispatchers.Unconfined))
    private val sink = RecordingNotificationSink(NotificationKind.MISSING_MESSAGES)
    private val shown: List<RoomId> get() = sink.shown.map { it.roomId }

    private fun TestScope.start(): MissingMessagesNotifier {
        val notifier = MissingMessagesNotifier(
            backgroundScope, messaging, MutableStateFlow(listOf(dm, group)), prefs, watched, activeElsewhere, woken, sink,
        )
        notifier.start()
        runCurrent()
        return notifier
    }

    @Test
    fun runEnd_activeOnAPc_staysQuiet_unlessAPushWokeThePhone() = runTest {
        messaging.missingNewest.value = setOf(groupId)
        activeElsewhere.value = true
        val notifier = start()
        notifier.atRunEnd()
        assertTrue(shown.isEmpty())

        woken.value = true
        notifier.atRunEnd()
        assertEquals(listOf(groupId), shown)
    }

    @Test
    fun runEnd_newestMissing_saysSoOnceAcrossRuns_untilTheyAreThere() = runTest {
        messaging.missingNewest.value = setOf(groupId)
        start().atRunEnd()
        assertEquals(listOf(groupId), shown)

        val nextRun = start()
        nextRun.atRunEnd()
        assertEquals(1, shown.size)
        assertTrue(sink.cleared.isEmpty())

        messaging.missingNewest.value = emptySet()
        runCurrent()
        assertTrue(groupId in sink.cleared)
        messaging.missingNewest.value = setOf(groupId)
        runCurrent()
        nextRun.atRunEnd()
        assertEquals(2, shown.size)
    }

    @Test
    fun runEnd_mutedRoom_saysNothing() = runTest {
        prefs.update { it.copy(mutedRooms = listOf(roomKey(groupId))) }
        messaging.missingNewest.value = setOf(groupId)
        start().atRunEnd()
        assertTrue(shown.isEmpty())
    }

    @Test
    fun runEnd_alertForDirectAndMentions_saysItOfDmsOnly() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(alertFor = AlertFor.DIRECT_AND_MENTIONS)) }
        messaging.missingNewest.value = setOf(groupId, dmId)
        start().atRunEnd()
        assertEquals(listOf(dmId), shown)
    }

    @Test
    fun runEnd_beforeTheRoomsWereCounted_saysNothingAndForgetsNothing() = runTest {
        prefs.update { it.copy(toldOfMissing = listOf(roomKey(groupId))) }
        messaging.unread.value = null
        start().atRunEnd()
        assertEquals(listOf(roomKey(groupId)), prefs.prefs.value.toldOfMissing)
        assertTrue(shown.isEmpty())
    }

    @Test
    fun watched_takesTheNotificationsBack() = runTest {
        messaging.missingNewest.value = setOf(groupId)
        start().atRunEnd()
        watched.value = true
        runCurrent()
        assertEquals(listOf(groupId), sink.cleared)
    }
}
