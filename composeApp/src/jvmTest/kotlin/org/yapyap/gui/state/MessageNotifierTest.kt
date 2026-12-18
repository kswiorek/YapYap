package org.yapyap.gui.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceMemberView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.FileId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.MessageAttachment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class MessageNotifierTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")
    private val room =
        RoomDetails(
            RoomId(Uuid.random()),
            "General",
            RoomType.TEXT_CHANNEL,
            spaceId = null,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        )

    private val unsupportedRoom =
        RoomDetails(
            RoomId(Uuid.random()),
            "Future",
            RoomType.UNSUPPORTED,
            spaceId = null,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        )

    private val space = SpaceDetails(
        spaceId = SpaceId(RoomId(Uuid.random())),
        name = "Club",
        archived = false,
        joinPolicy = JoinPolicy.OPEN,
        localRole = RoomMemberRole.MEMBER,
        defaultRoleId = RoleId(Uuid.random()),
        roles = emptyList(),
        metadata = emptyMap(),
        media = emptyMap(),
        members = emptyList<SpaceMemberView>(),
        rooms = emptyList(),
    )

    private val spaceRoom =
        RoomDetails(
            RoomId(Uuid.random()),
            "Lobby",
            RoomType.TEXT_CHANNEL,
            spaceId = space.spaceId,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        )

    /** A room the core does not list (a control room, or a room with a broken space link): not in the room list. */
    private val unlistedRoom =
        RoomDetails(
            RoomId(Uuid.random()),
            "Unlisted",
            RoomType.TEXT_CHANNEL,
            spaceId = null,
            archived = false,
            members = emptyList(),
            accessBits = emptySet(),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        )

    private fun listed(details: RoomDetails, placement: RoomPlacement = RoomPlacement.MAIN) = RoomListItem(
        details = details,
        preview = null,
        pinned = false,
        muted = false,
        hidden = false,
        unread = false,
        mentionDot = false,
        title = details.name,
        placement = placement,
    )

    private val events = MutableSharedFlow<IncomingMessageEvent>()
    private val prefs = MutableStateFlow(UiPreferences.DEFAULT)
    private val focused = MutableStateFlow(false)
    private val sink = RecordingNotificationSink()
    private val sound = RecordingNotificationSound()
    private var now: Duration = Duration.ZERO

    private data class Shown(val roomId: RoomId, val title: String, val body: String, val silent: Boolean)

    private class RecordingNotificationSink : NotificationSink {
        val shown = Channel<Shown>(Channel.UNLIMITED)
        override fun notify(roomId: RoomId, title: String, body: String, silent: Boolean) {
            shown.trySend(Shown(roomId, title, body, silent))
        }
    }

    private class RecordingNotificationSound : NotificationSound {
        var plays = 0
            private set

        override fun play() {
            plays++
        }
    }

    /** Notification text is read from resources off the test dispatcher, so this waits in real time. */
    private suspend fun nextNotification(): Shown =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { sink.shown.receive() } }

    /** Makes the notifier eligible again and sends a probe: only the probe may arrive. */
    private suspend fun TestScope.assertNothingNotifiedBeforeProbe() {
        focused.value = false
        prefs.value = UiPreferences.DEFAULT
        deliver(text = "probe")
        assertEquals("probe", nextNotification().body)
    }

    private fun account(id: AccountId, name: String) = AccountView(
        accountId = id,
        displayName = name,
        role = AccountRole.MEMBER,
        status = IdentityStatus.ACTIVE,
        isLocal = id == me,
        availability = AccountAvailability(AvailabilityLabel.entries.first(), null),
        devices = emptyList(),
    )

    private val requestRoom = room.copy(roomId = RoomId(Uuid.random()), name = "Requests")
    private val blockedRoom = room.copy(roomId = RoomId(Uuid.random()), name = "Blocked")
    private val hiddenRoom = room.copy(roomId = RoomId(Uuid.random()), name = "Hidden")

    private fun TestScope.start() {
        val accounts = listOf(account(me, "Me"), account(alice, "Alice"))
        MessageNotifier(
            scope = backgroundScope,
            events = events,
            accounts = MutableStateFlow(accounts),
            localAccount = MutableStateFlow(accounts.first()),
            rooms = MutableStateFlow(
                listOf(room, unsupportedRoom, spaceRoom).map { listed(it) } + listOf(
                    listed(requestRoom, RoomPlacement.OTHERS),
                    listed(blockedRoom, RoomPlacement.BLOCKED),
                    listed(hiddenRoom, RoomPlacement.HIDDEN),
                ),
            ),
            spaces = MutableStateFlow(listOf(space)),
            prefs = prefs,
            windowFocused = focused,
            sink = sink,
            sound = sound,
            clock = { now },
        ).start()
        runCurrent()
    }

    private suspend fun TestScope.deliver(
        from: AccountId = alice,
        text: String = "hello",
        attachments: List<MessageAttachment> = emptyList(),
        inRoom: RoomDetails = room,
    ) {
        val id = MessageId(Uuid.random())
        events.emit(
            IncomingMessageEvent(
                inRoom.roomId,
                from,
                MessageDisplayItem.Text(id, from, Instant.fromEpochMilliseconds(0), text, attachments),
            ),
        )
        runCurrent()
    }

    @Test
    fun message_fromSomeoneElse_notifiesWithSenderRoomAndPlainBody() = runTest {
        start()
        deliver(text = "**hello** there")
        val shown = nextNotification()
        assertTrue("Alice" in shown.title && "General" in shown.title, shown.title)
        assertEquals("hello there", shown.body)
        assertEquals(room.roomId, shown.roomId)
        assertFalse(shown.silent)
    }

    @Test
    fun message_fromMe_isSkipped() = runTest {
        start()
        deliver(from = me)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inRoomOfUnsupportedType_isSkipped() = runTest {
        start()
        deliver(inRoom = unsupportedRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inRoomNotInTheRoomList_isSkipped() = runTest {
        start()
        deliver(inRoom = unlistedRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inMessageRequestRoom_isSkipped() = runTest {
        start()
        deliver(inRoom = requestRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inBlockedRoom_isSkipped() = runTest {
        start()
        deliver(inRoom = blockedRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inHiddenRoom_isSkipped() = runTest {
        start()
        deliver(inRoom = hiddenRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inMutedRoom_isSkipped() = runTest {
        prefs.value = prefs.value.copy(mutedRooms = listOf(roomKey(room.roomId)))
        start()
        deliver()
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inHiddenSpaceRoom_isSkipped() = runTest {
        prefs.value = prefs.value.copy(hiddenRooms = listOf(roomKey(spaceRoom.roomId)))
        start()
        deliver(inRoom = spaceRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inMutedSpaceRoom_isSkipped() = runTest {
        prefs.value = prefs.value.copy(mutedRooms = listOf(roomKey(spaceRoom.roomId)))
        start()
        deliver(inRoom = spaceRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inSpaceRoom_titlesWithSpaceAndRoomName() = runTest {
        start()
        deliver(inRoom = spaceRoom)
        val title = nextNotification().title
        assertTrue("Alice" in title && "Club" in title && "Lobby" in title, title)
    }

    @Test
    fun message_desktopNotificationsOff_isSkipped() = runTest {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(desktopNotifications = false))
        start()
        deliver()
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_windowFocused_isSkipped() = runTest {
        focused.value = true
        start()
        deliver()
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_windowFocusedWithNotifyWhenFocused_notifies() = runTest {
        focused.value = true
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(notifyWhenFocused = true))
        start()
        deliver()
        assertEquals("hello", nextNotification().body)
    }

    @Test
    fun message_withNoTextAndNoFiles_isSkipped() = runTest {
        start()
        deliver(text = "  ")
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_withSoundOn_playsSoundWithNotification() = runTest {
        start()
        deliver()
        nextNotification()
        assertEquals(1, sound.plays)
    }

    @Test
    fun message_withSoundOff_notifiesSilentWithoutPlayingSound() = runTest {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(sound = false))
        start()
        deliver()
        assertTrue(nextNotification().silent)
        assertEquals(0, sound.plays)
    }

    @Test
    fun message_desktopNotificationsOff_playsNoSound() = runTest {
        prefs.value = prefs.value.copy(notifications = prefs.value.notifications.copy(desktopNotifications = false))
        start()
        deliver()
        assertNothingNotifiedBeforeProbe()
        assertEquals(1, sound.plays, "only the probe, sent after the preference was restored, plays")
    }

    @Test
    fun message_withOnlyAFile_notifiesWithFileText() = runTest {
        start()
        deliver(text = "", attachments = listOf(MessageAttachment(FileId("a".repeat(64)), "a.png", null, 10)))
        assertTrue(nextNotification().body.isNotBlank())
    }

    @Test
    fun message_backlogInOneRoom_alertsOnceThenUpdatesSilently() = runTest {
        start()
        deliver(text = "one")
        val first = nextNotification()
        assertFalse(first.silent)
        assertEquals(1, sound.plays)
        now += MESSAGE_BURST_WINDOW - 1.milliseconds
        deliver(text = "two")
        val second = nextNotification()
        assertTrue(second.silent)
        assertEquals("two", second.body)
        assertEquals(1, sound.plays)
        now += 1.milliseconds
        deliver(text = "three")
        assertTrue(nextNotification().silent)
        assertEquals(1, sound.plays)
    }

    @Test
    fun message_afterBurstWindow_alertsAgain() = runTest {
        start()
        deliver(text = "one")
        assertFalse(nextNotification().silent)
        now += MESSAGE_BURST_WINDOW
        deliver(text = "two")
        assertFalse(nextNotification().silent)
        assertEquals(2, sound.plays)
    }

    @Test
    fun message_backlogInDifferentRooms_alertsOncePerRoom() = runTest {
        start()
        deliver(inRoom = room, text = "general")
        assertFalse(nextNotification().silent)
        deliver(inRoom = spaceRoom, text = "lobby")
        assertFalse(nextNotification().silent)
        assertEquals(2, sound.plays)
    }
}
