package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.markdown.DiscordMarkdownTransformer
import org.yapyap.gui.mentions.ReferenceNames
import org.yapyap.gui.prefs.AlertedPosition
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.runtime.message.RoomUnread
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.notify_sent_file
import yapyap.composeapp.generated.resources.notify_space_room
import yapyap.composeapp.generated.resources.notify_title
import yapyap.composeapp.generated.resources.room_unknown_user
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A room's consecutive notifications within this gap are one burst: the first alerts and the rest update silently.
 * Measured from the emulator's 2026-12-18 backlog log (72 MESSAGE_INGESTED): synced clusters of 12, 25 and 32
 * messages had intra-burst gaps up to 0.686 s, while the next separate message came 5.38 s later (and later gaps
 * were 17 s, 26 s, 41 s and 120 s); 2 s leaves ~3x headroom over the slowest synced message and splits distinct sends.
 */
internal val MESSAGE_BURST_WINDOW = 2.seconds

/**
 * Raises a system notification for the unread messages of a room this device has not alerted for yet, and takes it back
 * when the room is read, here or on another device of the account. How far it has alerted is kept in the preferences,
 * so a notification the user dismissed does not return at the next start.
 *
 * Nothing is raised while the room is muted, hidden (a space room kept out of the sidebar) or blocked, while desktop
 * notifications are off, or while the window has focus (and "notify when focused" is off); those messages count as
 * alerted, so they don't surface later. A room that is not in the unified room list [rooms] (control rooms, unlisted
 * rooms and rooms with a broken space link never are), not on the Main list (a message request raises only its entry's
 * count; docs/friends/friends.md §5.3) or of a type this version cannot open waits until it is.
 *
 * The first message of a burst in a room alerts; later messages within [MESSAGE_BURST_WINDOW] of the last one update
 * the room's notification silently (a replacing notification on libnotify and Android; the AWT tray fallback has no
 * replace or silent hint). The bundled sound plays with an alert, only while the sound preference is on; with it off,
 * the notification is raised silent. One per running node: [YapSession] starts it.
 */
class MessageNotifier(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val accounts: StateFlow<List<AccountView>>,
    private val rooms: StateFlow<List<RoomListItem>>,
    private val spaces: StateFlow<List<SpaceDetails>>,
    private val prefs: UiPreferencesController,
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
        messaging = runtime.messaging,
        accounts = runtime.identity.accounts,
        rooms = rooms,
        spaces = runtime.spaces.spaces,
        prefs = session.prefsController,
        windowFocused = session.windowFocused,
        sink = session.notificationSink,
        sound = session.notificationSound,
    )

    private val lastNotifiedAt = mutableMapOf<RoomId, Duration>()

    /** What was unread in each room when it was last dealt with; null for a room with nothing unread. */
    private val handled = mutableMapOf<RoomId, RoomUnread?>()

    fun start() {
        scope.launch {
            combine(messaging.unread.filterNotNull(), rooms) { unread, rooms -> unread to rooms }
                .conflate()
                .collect { (unread, rooms) -> follow(unread, rooms) }
        }
    }

    private suspend fun follow(unread: Map<RoomId, RoomUnread>, rooms: List<RoomListItem>) {
        for (room in rooms) {
            val id = room.details.roomId
            val now = unread[id]
            if (id in handled && handled[id] == now) continue
            when {
                now == null -> clear(id)
                waits(room) -> continue
                // A failed read is tried again with the room's next change.
                runGuarded { alert(room) }.isFailure -> continue
            }
            handled[id] = now
        }
        // An empty list has not been loaded yet.
        if (rooms.isNotEmpty()) forgetRoomsNotIn(rooms)
    }

    private fun forgetRoomsNotIn(rooms: List<RoomListItem>) {
        val listed = rooms.map { it.details.roomId }.toSet()
        (handled.keys - listed).forEach { gone ->
            sink.clear(NotificationKind.MESSAGE, gone)
            handled -= gone
        }
        // Also of rooms that went away while the node was not running.
        val keys = listed.map(::roomKey).toSet()
        if (!keys.containsAll(prefs.prefs.value.alerted.keys)) {
            prefs.update { it.copy(alerted = it.alerted.filterKeys(keys::contains)) }
        }
    }

    /** Whether [room] may still turn into one that notifies: its messages then alert, so nothing is recorded yet. */
    private fun waits(room: RoomListItem): Boolean =
        !room.openable || room.placement == RoomPlacement.OTHERS || room.placement == RoomPlacement.HIDDEN

    private fun clear(roomId: RoomId) {
        sink.clear(NotificationKind.MESSAGE, roomId)
        // Everything the room holds is read, which covers all that was alerted for.
        if (roomKey(roomId) in prefs.prefs.value.alerted) {
            prefs.update { it.copy(alerted = it.alerted - roomKey(roomId)) }
        }
    }

    private suspend fun alert(room: RoomListItem) {
        val id = room.details.roomId
        val alerted = prefs.prefs.value.alerted[roomKey(id)]?.toPosition() ?: ReadPosition.NOTHING
        val (messages, position) = messaging.unreadMessages(id, alerted)
        if (mayNotify(room)) messages.lastOrNull()?.let { notify(room, it) }
        prefs.update { it.copy(alerted = it.alerted + (roomKey(id) to AlertedPosition.of(position))) }
    }

    private fun mayNotify(room: RoomListItem): Boolean {
        val current = prefs.prefs.value
        val key = roomKey(room.details.roomId)
        return notificationsAllowed(current.notifications, windowFocused.value) &&
                room.placement == RoomPlacement.MAIN && key !in current.mutedRooms && key !in current.hiddenRooms
    }

    private suspend fun notify(room: RoomListItem, message: MessageDisplayItem) {
        val roomId = room.details.roomId
        val names = accounts.value.associate { it.accountId to it.displayName }
        val roomTitles = rooms.value.associate { it.details.roomId to it.title }
        val references = ReferenceNames(
            names, roomTitles, getString(Res.string.room_unknown_user), getString(Res.string.mention_unknown_room),
        )
        val body = bodyOf(message, references) ?: return
        val sender = names[message.accountId] ?: getString(Res.string.files_unknown_sender)
        val spaceName = room.details.spaceId?.let { id -> spaces.value.firstOrNull { it.spaceId == id }?.name }
        val title = spaceName?.let { getString(Res.string.notify_space_room, it, room.title) } ?: room.title
        val now = clock()
        val last = lastNotifiedAt[roomId]
        val alert = last == null || now - last >= MESSAGE_BURST_WINDOW
        lastNotifiedAt[roomId] = now
        raiseNotification(
            sink, sound, prefs.prefs.value.notifications, NotificationKind.MESSAGE, roomId,
            getString(Res.string.notify_title, sender, title), body, alert = alert,
        )
    }

    private suspend fun bodyOf(item: MessageDisplayItem, references: ReferenceNames): String? = when (item) {
        is MessageDisplayItem.Text -> DiscordMarkdownTransformer.stripToPlain(item.text, references).trim().ifEmpty {
            if (item.attachments.isEmpty()) null else getString(Res.string.notify_sent_file)
        }

        is MessageDisplayItem.Unreadable -> getString(Res.string.chat_unreadable_message)
        // Never notified: the core counts neither as unread.
        is MessageDisplayItem.Gap, is MessageDisplayItem.Call -> null
    }
}
