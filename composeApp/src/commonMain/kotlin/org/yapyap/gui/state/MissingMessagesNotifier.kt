package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.AlertFor
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.NotificationContent
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.orchestrator.runtime.message.MessagingService
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.notify_missing_messages

/**
 * Says "You may have new messages" of each room whose newest messages a phone could not fetch before its run in the
 * background ended, once until they are there, and takes that back when they are. A room that would not notify of them
 * is left out, and so is every room while the user is active on one of their desktops ([quietForDesktop]). One per
 * running node on a phone.
 */
internal class MissingMessagesNotifier(
    private val scope: CoroutineScope,
    private val messaging: MessagingService,
    private val rooms: StateFlow<List<RoomListItem>>,
    private val prefs: UiPreferencesController,
    private val watched: StateFlow<Boolean>,
    private val activeElsewhere: StateFlow<Boolean>,
    private val wokenByPush: StateFlow<Boolean>,
    private val sink: NotificationSink,
) {
    fun start() {
        scope.launch {
            // Which rooms miss messages is known once the unread ones were counted.
            messaging.unread.filterNotNull().first()
            combine(messaging.missingNewest, watched) { missing, watched -> if (watched) emptySet() else missing.keys() }
                .collect { stillMissing ->
                    val gone = prefs.prefs.value.toldOfMissing.filter { it !in stillMissing }
                    if (gone.isEmpty()) return@collect
                    gone.forEach { key -> roomOfKey(key)?.let { sink.clear(NotificationKind.MISSING_MESSAGES, it) } }
                    prefs.update { it.copy(toldOfMissing = it.toldOfMissing - gone.toSet()) }
                }
        }
    }

    /** The node is about to stop: what is missing now stays missing until the next run. */
    suspend fun atRunEnd() {
        val current = prefs.prefs.value
        if (!notificationsAllowed(current.notifications, watched.value) || messaging.unread.value == null) return
        if (!wokenByPush.value && quietForDesktop(current.notifications, activeElsewhere.value)) return
        val missing = messaging.missingNewest.value
        val tell = rooms.value.filter {
            it.details.roomId in missing && roomKey(it.details.roomId) !in current.toldOfMissing && it.openable &&
                    mayNotifyOf(current, it) &&
                    // Nobody can say whether a missing message mentions the user.
                    (current.notifications.alertFor == AlertFor.ALL || it.details.type == RoomType.DIRECT)
        }
        if (tell.isEmpty()) return
        val body = getString(Res.string.notify_missing_messages)
        tell.forEach {
            sink.notify(NotificationKind.MISSING_MESSAGES, it.details.roomId, NotificationContent(it.title, body, silent = true))
        }
        prefs.update { it.copy(toldOfMissing = it.toldOfMissing + tell.map { room -> roomKey(room.details.roomId) }) }
    }

    private fun Set<RoomId>.keys(): Set<String> = map(::roomKey).toSet()
}
