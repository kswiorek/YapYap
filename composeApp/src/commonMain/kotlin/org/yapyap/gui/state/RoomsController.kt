package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_empty_title
import kotlin.time.Clock

/**
 * One room of the unified list, standalone or in a space ([RoomDetails.spaceId]). Every shell surface (sidebars,
 * notifications, the taskbar badge, the space panes) reads these rows and no other room source.
 */
data class RoomListItem(
    val details: RoomDetails,
    val preview: RoomPreview?,
    val pinned: Boolean,
    val muted: Boolean,
    /** Kept out of the sidebar by the local account; a space room is never left (R9). */
    val hidden: Boolean,
    val unread: Boolean,
    /** Honest mention signal: true = latest preview mentions me (count unknown). */
    val mentionDot: Boolean,
    val title: String,
) {
    /** False for a room of a type this version does not know: it is listed but never opened. */
    val openable: Boolean get() = details.type != RoomType.UNSUPPORTED

    /** What the local account may do here; the core's effective archive (own or space) makes it read only. */
    val access: RoomAccess get() = roomAccess(details.accessBits, details.archived)
}

fun roomKey(id: RoomId): String = id.value.toString()

/** A room's name, or for an unnamed room the other members' names (never yourself); blank when neither. */
fun roomTitle(details: RoomDetails, names: Map<AccountId, String>, localId: AccountId?): String =
    details.name.ifBlank {
        details.members.filter { it.accountId != localId }
            .mapNotNull { names[it.accountId] }
            .sorted()
            .joinToString(", ")
    }

/** A room's preview; a failed read shows the room without one, and the next message event reads it again. */
suspend fun readPreview(messaging: MessagingService, details: RoomDetails): RoomPreview? =
    if (details.type == RoomType.UNSUPPORTED) null
    else runGuarded { messaging.roomPreview(details.roomId) }.getOrNull()

fun roomListItem(
    details: RoomDetails,
    preview: RoomPreview?,
    title: String,
    localId: AccountId?,
    lastReadAt: Map<String, Long>,
    pinned: List<String>,
    muted: List<String>,
    hidden: List<String>,
): RoomListItem {
    val key = roomKey(details.roomId)
    val lastRead = lastReadAt[key] ?: 0L
    val ts = preview?.timestamp?.toEpochMilliseconds() ?: 0L
    val unread = ts > lastRead && preview != null && preview.senderAccountId != localId
    val previewText = (preview?.item as? MessageDisplayItem.Text)?.text
    val mentionDot = previewText != null && localId != null &&
            preview.senderAccountId != localId &&
            MentionMatcher.mentionsMe(previewText, localId)
    return RoomListItem(
        details = details,
        preview = preview,
        pinned = key in pinned,
        muted = key in muted,
        hidden = key in hidden,
        unread = unread,
        mentionDot = mentionDot,
        title = title,
    )
}

/**
 * Composes the one room list, space rooms included: projection order from `rooms.rooms`, sorted by
 * local pins → preview timestamp desc → name (docs/gui/03-ux-patterns.md §2.1).
 */
class RoomsController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
    private val prefs: UiPreferencesController,
) {
    private val previewTick = MutableStateFlow(0L)
    private val _items = MutableStateFlow<List<RoomListItem>>(emptyList())
    val items: StateFlow<List<RoomListItem>> = _items.asStateFlow()

    fun start() {
        scope.launch {
            combine(
                runtime.rooms.rooms,
                runtime.identity.accounts,
                runtime.identity.localAccount,
                prefs.prefs,
                previewTick,
            ) { rooms, accounts, local, p, _ ->
                buildItems(rooms, accounts, local?.accountId, p.lastReadAt, p.pinnedRooms, p.mutedRooms, p.hiddenRooms)
            }.collect { _items.value = it }
        }
        scope.launch {
            runtime.messaging.incomingMessageEvents.collect { refreshPreviews() }
        }
    }

    fun refreshPreviews() {
        previewTick.value = Clock.System.now().toEpochMilliseconds()
    }

    private suspend fun buildItems(
        rooms: List<RoomDetails>,
        accounts: List<AccountView>,
        localId: AccountId?,
        lastReadAt: Map<String, Long>,
        pinned: List<String>,
        muted: List<String>,
        hidden: List<String>,
    ): List<RoomListItem> {
        val names = accounts.associate { it.accountId to it.displayName }
        val emptyTitle = getString(Res.string.room_empty_title)
        val previews = coroutineScope {
            rooms.map { details ->
                async { readPreview(runtime.messaging, details) }
            }.awaitAll()
        }
        return rooms.zip(previews) { details, preview ->
            val title = roomTitle(details, names, localId).ifBlank { emptyTitle }
            roomListItem(details, preview, title, localId, lastReadAt, pinned, muted, hidden)
        }.sortedWith(
            compareByDescending<RoomListItem> { it.pinned }
                .thenByDescending { it.preview?.timestamp?.toEpochMilliseconds() ?: Long.MIN_VALUE }
                .thenBy { it.title.lowercase() },
        )
    }
}
