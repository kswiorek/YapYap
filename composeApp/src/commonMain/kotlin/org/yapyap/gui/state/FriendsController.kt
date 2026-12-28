package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.friend.FriendService
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.settings.AccountSettingsService
import org.yapyap.protocol.AccountId
import kotlin.time.Clock
import kotlin.time.Duration
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.friends_action_failed

/**
 * The friends home and the account menus over `runtime.friends`: the listing of [FriendsListing], the actions, and
 * the Pending seen-state in the account's settings beside them. A refusal or a failure ends in a toast through [notify].
 */
class FriendsController(
    private val scope: CoroutineScope,
    private val friends: FriendService,
    accounts: StateFlow<List<AccountView>>,
    private val settings: AccountSettingsService,
    private val clock: Clock = Clock.System,
    private val notify: (String, ToastKind) -> Unit,
) {
    val relations: StateFlow<Relations> get() = friends.relations

    /** How long a request sent again after a decline is held back. */
    val requestCooldown: Duration get() = requestCooldown(settings.settings.value)

    val listing: StateFlow<FriendsListing> = combine(
        friends.relations, accounts, settings.settings,
    ) { rel, accts, own -> friendsListing(rel, accts, clock.now(), requestCooldown(own)) }
        .stateIn(scope, SharingStarted.Eagerly, FriendsListing.EMPTY)

    /** Incoming requests the Pending tab has not shown yet; the badge on the Friends entry. */
    val unseen: StateFlow<Int> = combine(listing, settings.settings) { l, own ->
        // Until the settings are read nobody knows which were seen.
        own?.let { unseenRequestCount(l, it.seenFriendRequests) } ?: 0
    }.stateIn(scope, SharingStarted.Eagerly, 0)

    fun request(account: AccountId) = act(account) { friends.request(it) }
    fun withdraw(account: AccountId) = act(account) { friends.withdraw(it) }
    fun decline(account: AccountId) = act(account) { friends.decline(it) }
    fun removeFriend(account: AccountId) = act(account) { friends.removeFriend(it) }
    fun block(account: AccountId) = act(account) { friends.block(it) }
    fun unblock(account: AccountId) = act(account) { friends.unblock(it) }

    /**
     * Marks every incoming request listed now as seen, on all devices of the account. Nobody asked for it, so one that
     * fails is silent: the next look at the tab marks them.
     */
    fun markPendingSeen() {
        val seen = settings.settings.value?.seenFriendRequests ?: return
        val shown = listing.value.incoming.associate { it.account.accountId to it.sentAt }
            .filter { (account, sentAt) -> isRequestUnseen(seen, account, sentAt) }
        if (shown.isNotEmpty()) scope.launch { runGuarded { settings.markFriendRequestsSeen(shown) } }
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
