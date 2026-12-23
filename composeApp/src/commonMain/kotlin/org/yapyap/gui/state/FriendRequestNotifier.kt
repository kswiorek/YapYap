package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.session.NotificationKind
import org.yapyap.gui.session.NotificationSink
import org.yapyap.gui.session.NotificationSound
import org.yapyap.gui.session.YapSession
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.notify_friend_request_body
import yapyap.composeapp.generated.resources.notify_friend_request_title
import kotlin.time.Clock

/**
 * Raises a system notification for each friend request that arrives while the node runs, unless the Pending tab has
 * shown it already, desktop notifications are off, or the window has focus (and "notify when focused" is off): the
 * requests waiting at start only count on the Friends badge. The notification names the DM with the requester, so a
 * tap opens it. One per running node: [YapSession] starts it.
 */
class FriendRequestNotifier(
    private val scope: CoroutineScope,
    private val relations: Flow<Relations>,
    private val accounts: StateFlow<List<AccountView>>,
    private val prefs: StateFlow<UiPreferences>,
    private val windowFocused: StateFlow<Boolean>,
    private val directRoom: suspend (AccountId) -> RoomId?,
    private val sink: NotificationSink,
    private val sound: NotificationSound,
    private val clock: Clock = Clock.System,
) {
    constructor(scope: CoroutineScope, runtime: OrchestratorRuntime, session: YapSession) : this(
        scope = scope,
        relations = runtime.friends.relations,
        accounts = runtime.identity.accounts,
        prefs = session.prefsController.prefs,
        windowFocused = session.windowFocused,
        directRoom = runtime.rooms::directRoom,
        sink = session.notificationSink,
        sound = session.notificationSound,
    )

    fun start() {
        scope.launch {
            var known: Set<AccountId>? = null
            relations.collect { current ->
                val before = known
                val shown = shownIncoming(current, clock.now(), prefs.value.friendRequestCooldown)
                known = shown.keys
                if (before == null) return@collect
                shown.filterKeys { it !in before }.forEach { (account, sentAt) ->
                    if (isRequestUnseen(prefs.value.seenFriendRequests, account, sentAt)) notify(account)
                }
            }
        }
    }

    private suspend fun notify(account: AccountId) {
        val current = prefs.value
        if (!notificationsAllowed(current.notifications, windowFocused.value)) return
        val room = directRoom(account) ?: return
        val name = accounts.value.firstOrNull { it.accountId == account }?.displayName
            ?: getString(Res.string.files_unknown_sender)
        raiseNotification(
            sink, sound, current.notifications, NotificationKind.FRIEND_REQUEST, room,
            getString(Res.string.notify_friend_request_title),
            getString(Res.string.notify_friend_request_body, name),
        )
    }
}
