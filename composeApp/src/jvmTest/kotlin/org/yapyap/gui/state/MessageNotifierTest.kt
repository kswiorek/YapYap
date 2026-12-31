package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.prefs.AlertedPosition
import org.yapyap.gui.prefs.MessageTextShown
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.ConversationContent
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotifiedMessage
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.item
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.gui.state.RoomFixtures.room
import org.yapyap.gui.state.RoomFixtures.space
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.MessageAttachment
class MessageNotifierTest {

    private class Notifier(private val test: TestScope, private val scope: CoroutineScope = test.backgroundScope) {
        val alice = AccountId("alice")
        val bob = AccountId("bob")
        val room = room()
        val unsupportedRoom = room(name = "Future", type = RoomType.UNSUPPORTED)
        val space = space()
        val spaceRoom = room(name = "Lobby", spaceId = space.spaceId)

        /** A room the core does not list (a control room, or a room with a broken space link): not in the room list. */
        val unlistedRoom = room(name = "Unlisted")
        val requestRoom = room(name = "Requests")
        val blockedRoom = room(name = "Blocked")
        val hiddenRoom = room(name = "Hidden")
        val rooms = MutableStateFlow(
            listOf(room, unsupportedRoom, spaceRoom).map { item(it) } + listOf(
                item(requestRoom, RoomPlacement.OTHERS),
                item(blockedRoom, RoomPlacement.BLOCKED),
                item(hiddenRoom, RoomPlacement.HIDDEN),
            ),
        )
        val messaging = FakeMessagingService()
        val focused = MutableStateFlow(false)
        val heldBack = MutableStateFlow(HeldBack.NOTHING)
        val handedOver = mutableListOf<Pair<RoomId, MessageId>>()
        val sink = RecordingNotificationSink(NotificationKind.MESSAGE)
        val sound = RecordingNotificationSound()
        var now: Duration = Duration.ZERO
        val prefs = memoryPrefs(test.backgroundScope)

        fun runCurrent() = test.runCurrent()

        fun childScope() = test.childScope()

        fun start(on: CoroutineScope = scope) {
            val accounts = listOf(account(me, "Me", local = true), account(alice, "Alice"), account(bob, "Bob"))
            MessageNotifier(
                scope = on,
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

        fun deliver(
            text: String = "hello",
            attachments: List<MessageAttachment> = emptyList(),
            inRoom: RoomDetails = room,
            from: AccountId = alice,
        ) {
            messaging.arrive(inRoom.roomId, RoomFixtures.text(text, from = from, attachments = attachments))
            runCurrent()
        }

        fun mute(details: RoomDetails, muted: Boolean = true) = change(details) { it.copy(muted = muted) }

        fun hide(details: RoomDetails, hidden: Boolean = true) = change(details) { it.copy(hidden = hidden) }

        private fun change(details: RoomDetails, transform: (RoomListItem) -> RoomListItem) =
            rooms.update { rows -> rows.map { if (it.details.roomId == details.roomId) transform(it) else it } }

        suspend fun nextNotification(): NotificationContent = awaitSignal { sink.next.receive() }.content

        /** The notifier reads texts off the test dispatcher: waits until it recorded that it dealt with [details]. */
        suspend fun awaitAlerted(details: RoomDetails) {
            awaitSignal { prefs.prefs.first { roomKey(details.roomId) in it.alerted } }
        }

        /** Makes the notifier eligible again and sends a probe: only the probe may arrive, and only it may play. */
        suspend fun assertNothingNotifiedBeforeProbe(case: String) {
            focused.value = false
            prefs.update { UiPreferences.DEFAULT.copy(alerted = it.alerted) }
            rooms.update { rows -> rows.map { it.copy(muted = false, hidden = false) } }
            deliver(text = "probe")
            assertEquals("probe", nextNotification().body, case)
            assertEquals(1, sound.plays, case)
        }
    }

    private fun notifier(test: suspend Notifier.() -> Unit) = runTest { Notifier(this).test() }

    @Test
    fun message_fromSomeoneElse_notifiesWithSenderRoomAndPlainBody() = notifier {
        start()
        deliver(text = "**hello** there")
        val shown = nextNotification()
        assertTrue("Alice" in shown.title && "General" in shown.title, shown.title)
        assertEquals("hello there", shown.body)
        assertEquals(room.roomId, sink.shown.single().roomId)
        assertFalse(shown.silent)
    }

    private class Skipped(
        val name: String,
        val text: String = "hello",
        val room: Notifier.() -> RoomDetails = { this.room },
        val given: Notifier.() -> Unit = {},
    )

    @Test
    fun message_thatMayNotNotify_raisesNothingAndPlaysNothing() = runTest {
        val cases = listOf(
            Skipped("room of an unsupported type", room = { unsupportedRoom }),
            Skipped("room not in the room list", room = { unlistedRoom }),
            Skipped("message request room", room = { requestRoom }),
            Skipped("blocked room", room = { blockedRoom }),
            Skipped("hidden room", room = { hiddenRoom }),
            Skipped("muted room", given = { mute(room) }),
            Skipped("hidden space room", room = { spaceRoom }, given = { hide(spaceRoom) }),
            Skipped("muted space room", room = { spaceRoom }, given = { mute(spaceRoom) }),
            Skipped("desktop notifications off", given = {
                prefs.update { it.copy(notifications = it.notifications.copy(desktopNotifications = false)) }
            }),
            Skipped("do not disturb", given = {
                prefs.update { it.copy(notifications = it.notifications.copy(doNotDisturb = true)) }
            }),
            Skipped("window focused", given = { focused.value = true }),
            Skipped("no text and no files", text = "  "),
        )
        for (case in cases) {
            val scope = childScope()
            val f = Notifier(this, scope)
            case.given(f)
            f.start()
            f.deliver(text = case.text, inRoom = case.room(f))
            f.assertNothingNotifiedBeforeProbe(case.name)
            scope.cancel()
        }
    }

    @Test
    fun message_inSpaceRoom_titlesWithSpaceAndRoomName() = notifier {
        start()
        deliver(inRoom = spaceRoom)
        val title = nextNotification().title
        assertTrue("Alice" in title && "Club" in title && "Lobby" in title, title)
    }

    @Test
    fun message_inRoomWithoutAName_titlesWithTheSenderAlone() = notifier {
        val unnamed = room(name = "")
        rooms.value += item(unnamed, title = "Alice")
        start()
        deliver(inRoom = unnamed)
        val shown = nextNotification()
        assertEquals("Alice", shown.title)
        assertNull(checkNotNull(shown.conversation).roomName)
    }

    @Test
    fun messages_arrivedTogether_areAllListedWithTheirSenders() = notifier {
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
    fun message_windowFocusedWithNotifyWhenFocused_notifies() = notifier {
        focused.value = true
        prefs.update { it.copy(notifications = it.notifications.copy(notifyWhenFocused = true)) }
        start()
        deliver()
        assertEquals("hello", nextNotification().body)
    }

    @Test
    fun message_withSoundOn_playsSoundWithNotification() = notifier {
        start()
        deliver()
        nextNotification()
        assertEquals(1, sound.plays)
    }

    @Test
    fun message_withSoundOff_notifiesSilentWithoutPlayingSound() = notifier {
        prefs.update { it.copy(notifications = it.notifications.copy(sound = false)) }
        start()
        deliver()
        assertTrue(nextNotification().silent)
        assertEquals(0, sound.plays)
    }

    @Test
    fun message_afterBurstWindowWithSoundOff_isSilentButNoUpdate() = notifier {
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
    fun message_withOnlyAFile_notifiesWithFileText() = notifier {
        start()
        deliver(text = "", attachments = listOf(MessageAttachment(FileId("a".repeat(64)), "a.png", null, 10)))
        assertTrue(nextNotification().body.isNotBlank())
    }

    @Test
    fun message_backlogInOneRoom_alertsOnceThenUpdatesSilently() = notifier {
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
    fun message_afterBurstWindow_alertsAgain() = notifier {
        start()
        deliver(text = "one")
        assertFalse(nextNotification().silent)
        now += MESSAGE_BURST_WINDOW
        deliver(text = "two")
        assertFalse(nextNotification().silent)
        assertEquals(2, sound.plays)
    }

    @Test
    fun message_backlogInDifferentRooms_alertsOncePerRoom() = notifier {
        start()
        deliver(inRoom = room, text = "general")
        assertFalse(nextNotification().silent)
        deliver(inRoom = spaceRoom, text = "lobby")
        assertFalse(nextNotification().silent)
        assertEquals(2, sound.plays)
    }

    @Test
    fun message_dismissedNotification_doesNotReturnAtTheNextStart() = notifier {
        val firstRun = childScope()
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
    fun message_arrivedWhileNotRunning_notifiesAtTheStart() = notifier {
        deliver(text = "waiting")
        start()
        assertEquals("waiting", nextNotification().body)
    }

    @Test
    fun message_readElsewhere_clearsTheNotification() = notifier {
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
    fun start_clearsWhatAnEarlierRunLeftForReadRooms() = notifier {
        start()
        assertTrue(room.roomId in sink.cleared)
    }

    @Test
    fun message_whileMuted_doesNotSurfaceOnceUnmuted() = notifier {
        mute(room)
        start()
        deliver(text = "muted")
        awaitAlerted(room)
        mute(room, muted = false)

        deliver(inRoom = spaceRoom, text = "elsewhere")

        assertEquals("elsewhere", nextNotification().body)
    }

    @Test
    fun alerted_ofARoomNoLongerListed_isForgotten() = notifier {
        prefs.update { it.copy(alerted = mapOf(roomKey(unlistedRoom.roomId) to AlertedPosition())) }
        start()
        assertTrue(prefs.prefs.value.alerted.isEmpty())
    }

    @Test
    fun message_ofARequest_notifiesOnceTheRoomIsOnMain() = notifier {
        start()
        deliver(inRoom = requestRoom, text = "hi")
        rooms.value = rooms.value.map { if (it.details == requestRoom) it.copy(placement = RoomPlacement.MAIN) else it }
        runCurrent()
        assertEquals("hi", nextNotification().body)
    }

    @Test
    fun message_heldBack_waitsAndNotifiesOnceItIsNot() = notifier {
        heldBack.value = HeldBack(all = true, rooms = emptySet())
        start()
        deliver(text = "quiet")
        assertTrue(prefs.prefs.value.alerted.isEmpty(), "not recorded as alerted")

        heldBack.value = HeldBack.NOTHING
        assertEquals("quiet", nextNotification().body)
    }

    @Test
    fun message_oneRoomHeldBack_theOthersNotify() = notifier {
        heldBack.value = HeldBack(all = false, rooms = setOf(room.roomId))
        start()
        deliver(text = "held")
        deliver(inRoom = spaceRoom, text = "lobby")
        assertEquals("lobby", nextNotification().body)
    }

    @Test
    fun message_heldBackThenWatched_countsAsAlerted() = notifier {
        heldBack.value = HeldBack(all = true, rooms = emptySet())
        start()
        deliver(text = "seen in the list")
        focused.value = true
        runCurrent()
        awaitAlerted(room)
        heldBack.value = HeldBack.NOTHING
        assertNothingNotifiedBeforeProbe("held back until watched")
    }

    @Test
    fun message_mayNotify_isHandedOverWhateverThisDeviceShows() = notifier {
        focused.value = true
        prefs.update { it.copy(notifications = it.notifications.copy(desktopNotifications = false)) }
        start()
        deliver()
        awaitAlerted(room)
        assertEquals(listOf(room.roomId), handedOver.map { it.first })
    }

    @Test
    fun message_mutedOrBlockedRoom_isNotHandedOver() = notifier {
        mute(room)
        start()
        deliver()
        deliver(inRoom = blockedRoom)
        awaitAlerted(room)
        awaitAlerted(blockedRoom)
        assertTrue(handedOver.isEmpty())
    }

    @Test
    fun message_alertForDirectAndMentions_notifiesOfTheLastMentionOnly() = notifier {
        prefs.update { it.copy(notifications = it.notifications.copy(alertFor = AlertFor.DIRECT_AND_MENTIONS)) }
        deliver(text = "nothing for you")
        deliver(text = "look @everyone")
        deliver(text = "nothing again")
        start()
        assertTrue("look" in nextNotification().body)
    }

    @Test
    fun message_alertForDirectAndMentions_notifiesOfAnyDirectMessage() = notifier {
        prefs.update { it.copy(notifications = it.notifications.copy(alertFor = AlertFor.DIRECT_AND_MENTIONS)) }
        val dm = room(type = RoomType.DIRECT)
        rooms.value += item(dm)
        start()
        deliver(text = "nothing for you")
        deliver(inRoom = dm, text = "hi")
        assertEquals("hi", nextNotification().body)
    }

    @Test
    fun message_textNotOnTheLockScreen_carriesAnotherBodyForIt() = notifier {
        prefs.update { it.copy(notifications = it.notifications.copy(messageText = MessageTextShown.NOT_ON_LOCK_SCREEN)) }
        start()
        deliver(text = "secret")
        val shown = nextNotification()
        assertEquals("secret", shown.body)
        assertFalse("secret" in checkNotNull(shown.lockedBody))
    }

    @Test
    fun message_textNever_isNowhereInTheNotification() = notifier {
        prefs.update { it.copy(notifications = it.notifications.copy(messageText = MessageTextShown.NEVER)) }
        start()
        deliver(text = "secret")
        assertFalse("secret" in nextNotification().toString())
    }
}
