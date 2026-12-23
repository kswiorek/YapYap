package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class MissingMessagesNotifierTest {
    private val dm = item(RoomType.DIRECT)
    private val group = item(RoomType.TEXT_CHANNEL)
    private val dmId = dm.details.roomId
    private val groupId = group.details.roomId
    private val messaging = FakeMessagingService()
    private val watched = MutableStateFlow(false)
    private val activeElsewhere = MutableStateFlow(false)
    private val woken = MutableStateFlow(false)
    private val prefs = UiPreferencesController(
        CoroutineScope(Dispatchers.Unconfined), readFile = { null }, writeFile = {}, onWriteError = {},
    )
    private val shown = mutableListOf<RoomId>()
    private val cleared = mutableListOf<RoomId>()
    private val sink = object : NotificationSink {
        override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
            assertEquals(NotificationKind.MISSING_MESSAGES, kind)
            shown += roomId
        }

        override fun clear(kind: NotificationKind, roomId: RoomId) {
            assertEquals(NotificationKind.MISSING_MESSAGES, kind)
            cleared += roomId
        }
    }

    private fun item(type: RoomType) = RoomListItem(
        details = RoomDetails(
            RoomId(Uuid.random()),
            "Room",
            type,
            spaceId = null,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        ),
        preview = null,
        pinned = false,
        muted = false,
        hidden = false,
        unread = false,
        mentionDot = false,
        title = "Room",
        placement = RoomPlacement.MAIN,
    )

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
        assertTrue(cleared.isEmpty())

        messaging.missingNewest.value = emptySet()
        runCurrent()
        assertTrue(groupId in cleared)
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
        assertEquals(listOf(groupId), cleared)
    }
}
