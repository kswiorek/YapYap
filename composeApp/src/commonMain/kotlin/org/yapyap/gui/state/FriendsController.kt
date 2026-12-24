package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import kotlin.time.Clock
import kotlin.time.Duration
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.friends_action_failed

/**
 * The friends home and the account menus over `runtime.friends`: the listing of [FriendsListing], the actions, and
 * the Pending seen-state in the preferences beside them. A refusal or a failure ends in a toast through [notify].
 */
class FriendsController(
    private val scope: CoroutineScope,
    private val friends: FriendService,
    accounts: StateFlow<List<AccountView>>,
    private val prefs: UiPreferencesController,
    private val clock: Clock = Clock.System,
    private val notify: (String, ToastKind) -> Unit,
) {
    val relations: StateFlow<Relations> get() = friends.relations

    /** How long a request sent again after a decline is held back. */
    val requestCooldown: Duration get() = prefs.prefs.value.friendRequestCooldown

    val listing: StateFlow<FriendsListing> = combine(friends.relations, accounts) { rel, accts ->
        friendsListing(rel, accts, clock.now(), requestCooldown)
    }.stateIn(scope, SharingStarted.Eagerly, FriendsListing.EMPTY)

    /** Incoming requests the Pending tab has not shown yet; the badge on the Friends entry. */
    val unseen: StateFlow<Int> = combine(listing, prefs.prefs) { l, p -> unseenRequestCount(l, p.seenFriendRequests) }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    fun request(account: AccountId) = act(account) { friends.request(it) }
    fun withdraw(account: AccountId) = act(account) { friends.withdraw(it) }
    fun decline(account: AccountId) = act(account) { friends.decline(it) }
    fun removeFriend(account: AccountId) = act(account) { friends.removeFriend(it) }
    fun block(account: AccountId) = act(account) { friends.block(it) }
    fun unblock(account: AccountId) = act(account) { friends.unblock(it) }

    /** Marks every incoming request listed now as seen; entries of accounts that no longer have one go. */
    fun markPendingSeen() {
        val stillIncoming = friends.relations.value.incoming.keys.mapTo(mutableSetOf()) { it.id }
        val current = prefs.prefs.value.seenFriendRequests
        val seen = current.filterKeys { it in stillIncoming } +
                listing.value.incoming.associate { it.account.accountId.id to it.sentAt.toEpochMilliseconds() }
        if (seen != current) prefs.update { it.copy(seenFriendRequests = seen) }
    }

    private fun act(account: AccountId, call: suspend (AccountId) -> Outcome<FriendRefusal>) {
        scope.launch {
            val outcome = runGuarded { call(account) }.getOrElse {
                notify(getString(Res.string.friends_action_failed), ToastKind.Error)
                return@launch
            }
            if (outcome is Outcome.Refused) notify(RefusalText.friend(outcome.reason), ToastKind.Error)
        }
    }
}
