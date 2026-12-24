package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.prefs.AlertedPosition
import org.yapyap.gui.prefs.MessageTextShown
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ConversationContent
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.gui.session.NotifiedMessage
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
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
import kotlin.test.assertNull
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
    private val bob = AccountId("bob")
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

    private val messaging = FakeMessagingService()
    private val focused = MutableStateFlow(false)
    private val heldBack = MutableStateFlow(HeldBack.NOTHING)
    private val handedOver = mutableListOf<Pair<RoomId, MessageId>>()
    private val sink = RecordingNotificationSink()
    private val sound = RecordingNotificationSound()
    private var now: Duration = Duration.ZERO

    private data class Shown(
        val roomId: RoomId,
        val title: String,
        val body: String,
        val silent: Boolean,
        val update: Boolean,
        val lockedBody: String?,
        val conversation: ConversationContent?,
    )

    private class RecordingNotificationSink : NotificationSink {
        val shown = Channel<Shown>(Channel.UNLIMITED)
        override fun notify(kind: NotificationKind, roomId: RoomId, content: NotificationContent) {
            shown.trySend(
                Shown(
                    roomId, content.title, content.body, content.silent, content.update, content.lockedBody,
                    content.conversation,
                ),
            )
        }

        val cleared = mutableListOf<RoomId>()
        override fun clear(kind: NotificationKind, roomId: RoomId) {
            assertEquals(NotificationKind.MESSAGE, kind, "a friend request's notification is not the messages' to take back")
            cleared += roomId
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

    private val prefs = UiPreferencesController(
        CoroutineScope(Dispatchers.Unconfined), readFile = { null }, writeFile = {}, onWriteError = {},
    )

    /** Makes the notifier eligible again and sends a probe: only the probe may arrive. */
    private suspend fun TestScope.assertNothingNotifiedBeforeProbe() {
        focused.value = false
        prefs.update { UiPreferences.DEFAULT.copy(alerted = it.alerted) }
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

    private val rooms = MutableStateFlow(
        listOf(room, unsupportedRoom, spaceRoom).map { listed(it) } + listOf(
            listed(requestRoom, RoomPlacement.OTHERS),
            listed(blockedRoom, RoomPlacement.BLOCKED),
            listed(hiddenRoom, RoomPlacement.HIDDEN),
        ),
    )

    private fun TestScope.start(scope: CoroutineScope = backgroundScope) {
        val accounts = listOf(account(me, "Me"), account(alice, "Alice"), account(bob, "Bob"))
        MessageNotifier(
            scope = scope,
            messaging = messaging,
            accounts = MutableStateFlow(accounts),
            rooms = rooms,
            spaces = MutableStateFlow(listOf(space)),
            prefs = prefs,
            watched = focused,
            heldBack = heldBack,
            handOver = { room, messages -> handedOver += messages.map { room to it } },
            sink = sink,
            sound = sound,
            clock = { now },
        ).start()
        runCurrent()
    }

    private suspend fun TestScope.deliver(
        text: String = "hello",
        attachments: List<MessageAttachment> = emptyList(),
        inRoom: RoomDetails = room,
        from: AccountId = alice,
    ) {
        val id = MessageId(Uuid.random())
        messaging.arrive(
            inRoom.roomId,
            MessageDisplayItem.Text(id, from, Instant.fromEpochMilliseconds(0), text, attachments),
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
        prefs.update { it.copy(mutedRooms = listOf(roomKey(room.roomId))) }
        start()
        deliver()
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inHiddenSpaceRoom_isSkipped() = runTest {
        prefs.update { it.copy(hiddenRooms = listOf(roomKey(spaceRoom.roomId))) }
        start()
        deliver(inRoom = spaceRoom)
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_inMutedSpaceRoom_isSkipped() = runTest {
        prefs.update { it.copy(mutedRooms = listOf(roomKey(spaceRoom.roomId))) }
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
    fun message_inRoomWithoutAName_titlesWithTheSenderAlone() = runTest {
        val unnamed = room.copy(roomId = RoomId(Uuid.random()), name = "")
        rooms.value += listed(unnamed).copy(title = "Alice")
        start()
        deliver(inRoom = unnamed)
        val shown = nextNotification()
        assertEquals("Alice", shown.title)
        assertNull(checkNotNull(shown.conversation).roomName)
    }

    @Test
    fun messages_arrivedTogether_areAllListedWithTheirSenders() = runTest {
        deliver(text = "one")
        deliver(text = "two", from = bob)
        start()
        val shown = nextNotification()
        assertEquals("two", shown.body)
        val epoch = Instant.fromEpochMilliseconds(0)
        assertEquals(
            ConversationContent(
                roomName = "General",
                group = false,
                messages = listOf(NotifiedMessage("Alice", "one", epoch), NotifiedMessage("Bob", "two", epoch)),
            ),
            shown.conversation,
        )
    }

    @Test
    fun message_desktopNotificationsOff_isSkipped() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(desktopNotifications = false)) }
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
        prefs.update { it.copy(notifications = it.notifications.copy(notifyWhenFocused = true)) }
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
        prefs.update { it.copy(notifications = it.notifications.copy(sound = false)) }
        start()
        deliver()
        assertTrue(nextNotification().silent)
        assertEquals(0, sound.plays)
    }

    @Test
    fun message_afterBurstWindowWithSoundOff_isSilentButNoUpdate() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(sound = false)) }
        start()
        deliver(text = "one")
        nextNotification()
        now += MESSAGE_BURST_WINDOW
        deliver(text = "two")
        val second = nextNotification()
        assertTrue(second.silent)
        assertFalse(second.update)
    }

    @Test
    fun message_desktopNotificationsOff_playsNoSound() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(desktopNotifications = false)) }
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
        assertFalse(first.update)
        assertEquals(1, sound.plays)
        now += MESSAGE_BURST_WINDOW - 1.milliseconds
        deliver(text = "two")
        val second = nextNotification()
        assertTrue(second.silent)
        assertTrue(second.update)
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

    @Test
    fun message_dismissedNotification_doesNotReturnAtTheNextStart() = runTest {
        val firstRun = CoroutineScope(backgroundScope.coroutineContext + Job())
        start(firstRun)
        deliver(text = "seen")
        assertEquals("seen", nextNotification().body)
        awaitAlerted(room)
        firstRun.cancel()

        start()
        now += MESSAGE_BURST_WINDOW
        deliver(text = "new")
        assertEquals("new", nextNotification().body)
    }

    @Test
    fun message_arrivedWhileNotRunning_notifiesAtTheStart() = runTest {
        deliver(text = "waiting")
        start()
        assertEquals("waiting", nextNotification().body)
    }

    @Test
    fun message_readElsewhere_clearsTheNotification() = runTest {
        start()
        deliver()
        nextNotification()
        awaitAlerted(room)
        sink.cleared.clear()

        messaging.markRead(room.roomId)
        runCurrent()

        assertEquals(listOf(room.roomId), sink.cleared)
        assertTrue(prefs.prefs.value.alerted.isEmpty())
    }

    @Test
    fun start_clearsWhatAnEarlierRunLeftForReadRooms() = runTest {
        start()
        assertTrue(room.roomId in sink.cleared)
    }

    @Test
    fun message_whileMuted_doesNotSurfaceOnceUnmuted() = runTest {
        prefs.update { it.copy(mutedRooms = listOf(roomKey(room.roomId))) }
        start()
        deliver(text = "muted")
        awaitAlerted(room)
        prefs.update { it.copy(mutedRooms = emptyList()) }

        deliver(inRoom = spaceRoom, text = "elsewhere")

        assertEquals("elsewhere", nextNotification().body)
    }

    @Test
    fun alerted_ofARoomNoLongerListed_isForgotten() = runTest {
        prefs.update { it.copy(alerted = mapOf(roomKey(unlistedRoom.roomId) to AlertedPosition())) }
        start()
        assertTrue(prefs.prefs.value.alerted.isEmpty())
    }

    @Test
    fun message_ofARequest_notifiesOnceTheRoomIsOnMain() = runTest {
        start()
        deliver(inRoom = requestRoom, text = "hi")
        rooms.value = rooms.value.map { if (it.details == requestRoom) it.copy(placement = RoomPlacement.MAIN) else it }
        runCurrent()
        assertEquals("hi", nextNotification().body)
    }

    @Test
    fun message_heldBack_waitsAndNotifiesOnceItIsNot() = runTest {
        heldBack.value = HeldBack(all = true, rooms = emptySet())
        start()
        deliver(text = "quiet")
        assertTrue(prefs.prefs.value.alerted.isEmpty(), "not recorded as alerted")

        heldBack.value = HeldBack.NOTHING
        assertEquals("quiet", nextNotification().body)
    }

    @Test
    fun message_oneRoomHeldBack_theOthersNotify() = runTest {
        heldBack.value = HeldBack(all = false, rooms = setOf(room.roomId))
        start()
        deliver(text = "held")
        deliver(inRoom = spaceRoom, text = "lobby")
        assertEquals("lobby", nextNotification().body)
    }

    @Test
    fun message_heldBackThenWatched_countsAsAlerted() = runTest {
        heldBack.value = HeldBack(all = true, rooms = emptySet())
        start()
        deliver(text = "seen in the list")
        focused.value = true
        runCurrent()
        awaitAlerted(room)
        heldBack.value = HeldBack.NOTHING
        assertNothingNotifiedBeforeProbe()
    }

    @Test
    fun message_mayNotify_isHandedOverWhateverThisDeviceShows() = runTest {
        focused.value = true
        prefs.update { it.copy(notifications = it.notifications.copy(desktopNotifications = false)) }
        start()
        deliver()
        awaitAlerted(room)
        assertEquals(listOf(room.roomId), handedOver.map { it.first })
    }

    @Test
    fun message_mutedOrBlockedRoom_isNotHandedOver() = runTest {
        prefs.update { it.copy(mutedRooms = listOf(roomKey(room.roomId))) }
        start()
        deliver()
        deliver(inRoom = blockedRoom)
        awaitAlerted(room)
        awaitAlerted(blockedRoom)
        assertTrue(handedOver.isEmpty())
    }

    @Test
    fun message_alertForDirectAndMentions_notifiesOfTheLastMentionOnly() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(alertFor = AlertFor.DIRECT_AND_MENTIONS)) }
        deliver(text = "nothing for you")
        deliver(text = "look @everyone")
        deliver(text = "nothing again")
        start()
        assertTrue("look" in nextNotification().body)
    }

    @Test
    fun message_alertForDirectAndMentions_notifiesOfAnyDirectMessage() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(alertFor = AlertFor.DIRECT_AND_MENTIONS)) }
        val dm = room.copy(roomId = RoomId(Uuid.random()), type = RoomType.DIRECT)
        rooms.value += listed(dm)
        start()
        deliver(text = "nothing for you")
        deliver(inRoom = dm, text = "hi")
        assertEquals("hi", nextNotification().body)
    }

    @Test
    fun message_textNotOnTheLockScreen_carriesAnotherBodyForIt() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(messageText = MessageTextShown.NOT_ON_LOCK_SCREEN)) }
        start()
        deliver(text = "secret")
        val shown = nextNotification()
        assertEquals("secret", shown.body)
        assertFalse("secret" in checkNotNull(shown.lockedBody))
    }

    @Test
    fun message_textNever_isNowhereInTheNotification() = runTest {
        prefs.update { it.copy(notifications = it.notifications.copy(messageText = MessageTextShown.NEVER)) }
        start()
        deliver(text = "secret")
        assertFalse("secret" in nextNotification().toString())
    }

    /** The notifier reads texts off the test dispatcher: waits until it recorded that it dealt with [details]. */
    private suspend fun awaitAlerted(details: RoomDetails) = withContext(Dispatchers.Default) {
        withTimeout(10.seconds) { prefs.prefs.first { roomKey(details.roomId) in it.alerted } }
    }
}
