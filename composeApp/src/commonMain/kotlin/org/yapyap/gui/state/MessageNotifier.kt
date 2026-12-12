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
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.chat_unreadable_message
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.mention_unknown_room
import yapyap.composeapp.generated.resources.notify_sent_file
import yapyap.composeapp.generated.resources.notify_space_room
import yapyap.composeapp.generated.resources.notify_title
import yapyap.composeapp.generated.resources.room_empty_title
import yapyap.composeapp.generated.resources.room_unknown_user

/**
 * Raises a system notification for each incoming message from someone else, unless the room is
 * muted, hidden (a space room kept out of the sidebar) or of a type this version cannot open, desktop notifications are off, or the window has focus (and "notify when focused" is off).
 * The bundled sound plays with each raised notification, only while the sound preference is on.
 */
class MessageNotifier(
    private val scope: CoroutineScope,
    private val events: Flow<IncomingMessageEvent>,
    private val accounts: StateFlow<List<AccountView>>,
    private val localAccount: StateFlow<AccountView?>,
    private val rooms: StateFlow<List<RoomDetails>>,
    private val spaces: StateFlow<List<SpaceDetails>>,
    private val prefs: StateFlow<UiPreferences>,
    private val windowFocused: StateFlow<Boolean>,
    private val sink: NotificationSink,
    private val sound: NotificationSound,
) {
    constructor(scope: CoroutineScope, runtime: OrchestratorRuntime, session: YapSession) : this(
        scope = scope,
        events = runtime.messaging.incomingMessageEvents,
        accounts = runtime.identity.accounts,
        localAccount = runtime.identity.localAccount,
        rooms = runtime.rooms.rooms,
        spaces = runtime.spaces.spaces,
        prefs = session.prefsController.prefs,
        windowFocused = session.windowFocused,
        sink = session.notificationSink,
        sound = session.notificationSound,
    )

    fun start() {
        scope.launch { events.collect { notify(it) } }
    }

    private suspend fun notify(event: IncomingMessageEvent) {
        val localId = localAccount.value?.accountId
        val current = prefs.value
        val audible = current.notifications.desktopNotifications &&
                roomKey(event.roomId) !in current.mutedRooms &&
                roomKey(event.roomId) !in current.hiddenRooms &&
                (!windowFocused.value || current.notifications.notifyWhenFocused)
        if (event.senderAccountId == localId || !audible) return
        // A room of a type this version does not know is never opened, so it never calls for attention.
        if (rooms.value.any { it.roomId == event.roomId && it.type == RoomType.UNSUPPORTED }) return
        val names = accounts.value.associate { it.accountId to it.displayName }
        val spaceRooms = spaces.value.flatMap { space -> space.rooms.map { it.roomId to (space to it) } }.toMap()
        val roomTitles = rooms.value.associate { it.roomId to roomTitle(it, names, localId) } +
                spaceRooms.mapValues { it.value.second.name }
        val references = ReferenceNames(
            names, roomTitles, getString(Res.string.room_unknown_user), getString(Res.string.mention_unknown_room),
        )
        val body = bodyOf(event.item, references) ?: return
        val sender = names[event.senderAccountId] ?: getString(Res.string.files_unknown_sender)
        val room = roomTitles[event.roomId].orEmpty()
            .ifBlank { getString(Res.string.room_empty_title) }
            .let { name ->
                spaceRooms[event.roomId]?.let {
                    getString(
                        Res.string.notify_space_room,
                        it.first.name,
                        name
                    )
                } ?: name
            }
        // Requested before the notification is raised, so the sound is already requested when its text is seen.
        if (current.notifications.sound) sound.play()
        sink.notify(getString(Res.string.notify_title, sender, room), body)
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
