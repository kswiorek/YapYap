package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.IncomingMessageEvent
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.protocol.RoomId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.notify_sent_file
import yapyap.composeapp.generated.resources.notify_space_room
import yapyap.composeapp.generated.resources.notify_title
import yapyap.composeapp.generated.resources.room_unknown_user

/**
 * A room's consecutive notifications within this gap are one burst: the first alerts and the rest update silently.
 * Measured from the emulator's 2026-12-18 backlog log (72 MESSAGE_INGESTED): synced clusters of 12, 25 and 32
 * messages had intra-burst gaps up to 0.686 s, while the next separate message came 5.38 s later (and later gaps
 * were 17 s, 26 s, 41 s and 120 s); 2 s leaves ~3x headroom over the slowest synced message and splits distinct sends.
 */
internal val MESSAGE_BURST_WINDOW = 2.seconds

/**
 * Raises a system notification for each incoming message from someone else, unless the room is not in the unified
 * room list [rooms] (control rooms, unlisted rooms and rooms with a broken space link never are), muted, hidden (a
 * space room kept out of the sidebar), not on the Main list (a message request raises only its entry's count, a
 * blocked room nothing; docs/friends/friends.md §5.3) or of a type this version cannot open, desktop notifications are off, or the
 * window has focus (and "notify when focused" is off).
 * The first message of a burst in a room alerts; later messages within [MESSAGE_BURST_WINDOW] of the last one update
 * the room's notification silently (a replacing notification on libnotify and Android; the AWT tray fallback has no
 * replace or silent hint). The bundled sound plays with an alert, only while the sound preference is on; with it off,
 * the notification is raised silent. One per running node: [YapSession] starts it.
 */
class MessageNotifier(
    private val scope: CoroutineScope,
    private val events: Flow<IncomingMessageEvent>,
    private val accounts: StateFlow<List<AccountView>>,
    private val localAccount: StateFlow<AccountView?>,
    private val rooms: StateFlow<List<RoomListItem>>,
    private val spaces: StateFlow<List<SpaceDetails>>,
    private val prefs: StateFlow<UiPreferences>,
    private val windowFocused: StateFlow<Boolean>,
    private val sink: NotificationSink,
    private val sound: NotificationSound,
    private val clock: () -> Duration = monotonicClock(),
) {
    constructor(
        scope: CoroutineScope,
        runtime: OrchestratorRuntime,
        session: YapSession,
        rooms: StateFlow<List<RoomListItem>>,
    ) : this(
        scope = scope,
        events = runtime.messaging.incomingMessageEvents,
        accounts = runtime.identity.accounts,
        localAccount = runtime.identity.localAccount,
        rooms = rooms,
        spaces = runtime.spaces.spaces,
        prefs = session.prefsController.prefs,
        windowFocused = session.windowFocused,
        sink = session.notificationSink,
        sound = session.notificationSound,
    )

    private val lastNotifiedAt = mutableMapOf<RoomId, Duration>()

    fun start() {
        scope.launch { events.collect { notify(it) } }
    }

    private suspend fun notify(event: IncomingMessageEvent) {
        val localId = localAccount.value?.accountId
        val current = prefs.value
        val audible = notificationsAllowed(current.notifications, windowFocused.value) &&
                roomKey(event.roomId) !in current.mutedRooms &&
                roomKey(event.roomId) !in current.hiddenRooms
        if (event.senderAccountId == localId || !audible) return
        // Only rooms of the unified list call for attention: a control room, an unlisted room and a room with a broken
        // link are not in it, and a room of a type this version does not know is never opened.
        val room = rooms.value.firstOrNull { it.details.roomId == event.roomId }
            ?.takeIf { it.openable && it.placement == RoomPlacement.MAIN } ?: return
        val names = accounts.value.associate { it.accountId to it.displayName }
        val roomTitles = rooms.value.associate { it.details.roomId to it.title }
        val references = ReferenceNames(
            names, roomTitles, getString(Res.string.room_unknown_user), getString(Res.string.mention_unknown_room),
        )
        val body = bodyOf(event.item, references) ?: return
        val sender = names[event.senderAccountId] ?: getString(Res.string.files_unknown_sender)
        val spaceName = room.details.spaceId?.let { id -> spaces.value.firstOrNull { it.spaceId == id }?.name }
        val title = spaceName?.let { getString(Res.string.notify_space_room, it, room.title) } ?: room.title
        val now = clock()
        val last = lastNotifiedAt[event.roomId]
        val alert = last == null || now - last >= MESSAGE_BURST_WINDOW
        lastNotifiedAt[event.roomId] = now
        raiseNotification(
            sink, sound, current.notifications, event.roomId,
            getString(Res.string.notify_title, sender, title), body, alert = alert,
        )
    }

    private suspend fun bodyOf(item: MessageDisplayItem, references: ReferenceNames): String? = when (item) {
        is MessageDisplayItem.Text -> DiscordMarkdownTransformer.stripToPlain(item.text, references).trim().ifEmpty {
            if (item.attachments.isEmpty()) null else getString(Res.string.notify_sent_file)
        }

        is MessageDisplayItem.Unreadable -> getString(Res.string.chat_unreadable_message)
        // Never notified: the core keeps call log lines out of incoming events.
        is MessageDisplayItem.Gap, is MessageDisplayItem.Call -> null
    }
}
