package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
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
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.files_unknown_sender
import yapyap.composeapp.generated.resources.notify_friend_request_body
import yapyap.composeapp.generated.resources.notify_friend_request_title
import kotlin.time.Clock

/**
 * Raises a system notification for each friend request that arrives while the node runs, unless the Pending tab has
 * shown it already, do not disturb is on, desktop notifications are off, or the user watches the window (and "notify
 * when focused" is off): the requests waiting at start only count on the Friends badge. The notification names the DM with the requester, so a
 * tap opens it. One per running node: [YapSession] starts it.
 */
class FriendRequestNotifier(
    private val scope: CoroutineScope,
    private val relations: Flow<Relations>,
    private val accounts: StateFlow<List<AccountView>>,
    private val prefs: StateFlow<UiPreferences>,
    private val settings: StateFlow<AccountSettings?>,
    private val watched: StateFlow<Boolean>,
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
        settings = runtime.accountSettings.settings,
        watched = session.watched,
        directRoom = runtime.rooms::directRoom,
        sink = session.notificationSink,
        sound = session.notificationSound,
    )

    fun start() {
        scope.launch {
            var known: Set<AccountId>? = null
            // What was seen, on any device of the account, is known once the settings are read.
            settings.filterNotNull().first()
            relations.collect { current ->
                val before = known
                val own = settings.value ?: return@collect
                val shown = shownIncoming(current, clock.now(), requestCooldown(own))
                known = shown.keys
                if (before == null) return@collect
                shown.filterKeys { it !in before }.forEach { (account, sentAt) ->
                    if (isRequestUnseen(own.seenFriendRequests, account, sentAt)) notify(account)
                }
            }
        }
    }

    private suspend fun notify(account: AccountId) {
        val current = prefs.value
        if (!notificationsAllowed(current.notifications, watched.value)) return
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
