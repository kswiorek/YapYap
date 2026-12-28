package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.mentions.MentionMatcher
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.orchestrator.runtime.message.RoomPreview
import org.yapyap.orchestrator.runtime.message.RoomUnread
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.room_empty_title
import yapyap.composeapp.generated.resources.room_self_title
import kotlin.uuid.Uuid

/**
 * One room of the unified list, standalone or in a space ([RoomDetails.spaceId]). Every shell surface (sidebars,
 * notifications, the taskbar badge, the space panes) reads these rows and no other room source.
 */
data class RoomListItem(
    val details: RoomDetails,
    val preview: RoomPreview?,
    val pinned: Boolean,
    val muted: Boolean,
    /** Kept out of the lists by the local account: an archived standalone room, or a hidden room of a space. */
    val hidden: Boolean,
    val unread: Boolean,
    /** How many of the unread messages mention the local account. */
    val mentions: Int,
    val title: String,
    /** The list the room belongs to; only [RoomPlacement.MAIN] rooms notify, ring and show typing. */
    val placement: RoomPlacement,
) {
    /** False for a room of a type this version does not know: it is listed but never opened. */
    val openable: Boolean get() = details.type != RoomType.UNSUPPORTED

    /** A group room with no name, titled by its members' names: shown with the people icon. */
    val memberTitled: Boolean get() = isGroupRoom(details.type) && details.name.isBlank()

    /** Whether its messages may alert the user, on any device: on the Main list, neither muted nor hidden. */
    val audible: Boolean get() = placement == RoomPlacement.MAIN && !muted && !hidden

    /** What the local account may do here; the core's effective archive (own or space) makes it read only. */
    val access: RoomAccess get() = roomAccess(details.accessBits, details.archived)
}

fun roomKey(id: RoomId): String = id.value.toString()

/** The room [key] names, as [roomKey] wrote it; null for anything else. */
fun roomOfKey(key: String): RoomId? = Uuid.parseOrNull(key)?.let(::RoomId)

/**
 * The rooms of [items] that call for attention ([RoomListItem.audible]). The taskbar badge, the inbox's Unread and
 * Mentions tabs and the bell count only these.
 */
fun audibleRooms(items: List<RoomListItem>): List<RoomListItem> = items.filter { it.audible }

/** [selfTitle] for the account's own room, any other room's name, or for an unnamed room the other members' names (never yourself); blank when neither. */
fun roomTitle(details: RoomDetails, names: Map<AccountId, String>, localId: AccountId?, selfTitle: String): String =
    if (details.type == RoomType.SELF) selfTitle else details.name.ifBlank {
        details.members.filter { it.accountId != localId }
            .mapNotNull { names[it.accountId] }
            .sorted()
            .joinToString(", ")
    }

/** A room's preview; a failed read shows the room without one, and the next message event reads it again. */
suspend fun readPreview(messaging: MessagingService, details: RoomDetails): RoomPreview? =
    if (details.type == RoomType.UNSUPPORTED) null
    else runGuarded { messaging.roomPreview(details.roomId) }.getOrNull()

/**
 * How many of [roomId]'s unread messages mention [localId]; a failed read counts none, and the next change of the unread
 * messages reads them again.
 */
suspend fun unreadMentions(messaging: MessagingService, roomId: RoomId, localId: AccountId): Int =
    runGuarded {
        messaging.unreadMessages(roomId).messages
            .count { it is MessageDisplayItem.Text && MentionMatcher.mentionsMe(it.text, localId) }
    }.getOrDefault(0)

fun roomListItem(
    details: RoomDetails,
    preview: RoomPreview?,
    title: String,
    unread: Boolean,
    mentions: Int,
    settings: AccountSettings,
    placement: RoomPlacement,
): RoomListItem = RoomListItem(
    details = details,
    preview = preview,
    pinned = details.roomId in settings.pinnedRooms,
    muted = details.roomId in settings.mutedRooms,
    hidden = details.roomId in settings.hiddenRooms,
    unread = unread,
    mentions = mentions,
    title = title,
    placement = placement,
)

/**
 * Composes the one room list, space rooms included: projection order from `rooms.rooms`, sorted by
 * pins → preview timestamp desc → name (docs/modules/gui/03-ux-patterns.md §2.1). Each row carries its
 * [RoomPlacement], decided from the friend relations; the surfaces pick the rows they show. The list stays empty until
 * the account's settings are read, so nothing alerts for a room that turns out to be muted.
 */
class RoomsController(
    private val scope: CoroutineScope,
    private val runtime: OrchestratorRuntime,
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
                runtime.accountSettings.settings.filterNotNull(),
                // The previews are read again on a tick; the placement follows the relations.
                combine(previewTick, runtime.friends.relations, mentionsByUnreadRoom()) { _, relations, mentions ->
                    relations to mentions
                },
            ) { rooms, accounts, local, settings, (relations, mentions) ->
                buildItems(rooms, accounts, local?.accountId, relations, mentions, settings)
            }.collect { _items.value = it }
        }
        scope.launch {
            runtime.messaging.messageEvents.collect { refreshPreviews() }
        }
    }

    /** The rooms with unread messages, each with its [unreadMentions]; a room is read again only when its unread change. */
    private fun mentionsByUnreadRoom(): Flow<Map<RoomId, Int>> = flow {
        var counted = emptyMap<Pair<RoomId, RoomUnread>, Int>()
        combine(runtime.messaging.unread, runtime.identity.localAccount) { unread, local ->
            unread.orEmpty() to local?.accountId
        }.distinctUntilChanged().collect { (unread, localId) ->
            if (localId == null) {
                emit(unread.mapValues { 0 })
            } else {
                counted = unread.entries.associate { (roomId, state) ->
                    val key = roomId to state
                    key to (counted[key] ?: unreadMentions(runtime.messaging, roomId, localId))
                }
                emit(counted.entries.associate { (key, mentions) -> key.first to mentions })
            }
        }
    }

    fun refreshPreviews() {
        previewTick.update { it + 1 }
    }

    /** The row of one room the list does not hold, such as a DM nothing is stored of yet. */
    suspend fun itemFor(details: RoomDetails): RoomListItem {
        val names = runtime.identity.accounts.value.associate { it.accountId to it.displayName }
        val localId = runtime.identity.localAccount.value?.accountId
        val title = titleOf(details, names, localId)
        val unread = details.roomId in runtime.messaging.unread.value.orEmpty()
        val mentions = if (unread && localId != null) unreadMentions(runtime.messaging, details.roomId, localId) else 0
        return roomListItem(
            details, readPreview(runtime.messaging, details), title, unread, mentions,
            runtime.accountSettings.settings.value ?: AccountSettings(),
            placementOf(details, runtime.friends.relations.value, localId),
        )
    }

    private suspend fun titleOf(details: RoomDetails, names: Map<AccountId, String>, localId: AccountId?): String =
        roomTitle(details, names, localId, getString(Res.string.room_self_title))
            .ifBlank { getString(Res.string.room_empty_title) }

    private suspend fun buildItems(
        rooms: List<RoomDetails>,
        accounts: List<AccountView>,
        localId: AccountId?,
        relations: Relations,
        mentions: Map<RoomId, Int>,
        settings: AccountSettings,
    ): List<RoomListItem> {
        val names = accounts.associate { it.accountId to it.displayName }
        val previews = coroutineScope {
            rooms.map { details ->
                async { readPreview(runtime.messaging, details) }
            }.awaitAll()
        }
        return rooms.zip(previews) { details, preview ->
            val title = titleOf(details, names, localId)
            roomListItem(
                details, preview, title, details.roomId in mentions, mentions[details.roomId] ?: 0,
                settings,
                placementOf(details, relations, localId),
            )
        }.sortedWith(
            compareByDescending<RoomListItem> { it.pinned }
                .thenByDescending { it.preview?.timestamp?.toEpochMilliseconds() ?: Long.MIN_VALUE }
                .thenBy { it.title.lowercase() },
        )
    }
}
