package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import kotlin.time.Instant

/** A friend request to the local account, with when it was sent. */
data class IncomingRequest(val account: AccountView, val sentAt: Instant)

/** A request of the local account that was declined; it may ask again from [askAgainAt]. */
data class RejectedRequest(val account: AccountView, val askAgainAt: Instant)

/**
 * What the friends home lists, from the relations and the accounts known: only `ACTIVE` accounts other than the local
 * one, by display name; incoming requests newest first.
 */
data class FriendsListing(
    val friends: List<AccountView>,
    val incoming: List<IncomingRequest>,
    val outgoing: List<AccountView>,
    val rejected: List<RejectedRequest>,
    val blocked: List<AccountView>,
) {
    val online: List<AccountView> get() = friends.filter { it.availability.label == AvailabilityLabel.ONLINE }

    /** What the Pending tab lists. */
    val pendingCount: Int get() = incoming.size + outgoing.size + rejected.size

    companion object {
        val EMPTY = FriendsListing(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
    }
}

/**
 * What the friends home lists for [relations] and [accounts]; the rejections in [dismissedRejections] (account id →
 * epoch millis it may ask again) are left out, while a later rejection of the account, with another time, shows.
 */
fun friendsListing(
    relations: Relations,
    accounts: List<AccountView>,
    dismissedRejections: Map<String, Long>,
): FriendsListing {
    val shown = accounts.filter { it.status == IdentityStatus.ACTIVE && !it.isLocal }.associateBy { it.accountId }
    val byName = compareBy<AccountView> { it.displayName.lowercase() }
    fun listed(ids: Set<AccountId>) = ids.mapNotNull(shown::get).sortedWith(byName)
    return FriendsListing(
        friends = listed(relations.friends),
        incoming = relations.incoming.mapNotNull { (id, sentAt) -> shown[id]?.let { IncomingRequest(it, sentAt) } }
            .sortedByDescending { it.sentAt },
        outgoing = listed(relations.outgoing),
        rejected = relations.rejected.mapNotNull { (id, again) -> shown[id]?.let { RejectedRequest(it, again) } }
            .filter { dismissedRejections[it.account.accountId.id] != it.askAgainAt.toEpochMilliseconds() }
            .sortedWith(compareBy { it.account.displayName.lowercase() }),
        blocked = listed(relations.blocked),
    )
}

/** How many incoming requests the Pending tab has not shown yet: one a seen account sent again counts anew. */
fun unseenRequestCount(listing: FriendsListing, seen: Map<String, Long>): Int =
    listing.incoming.count { isRequestUnseen(seen, it.account.accountId, it.sentAt) }

/** Whether the request of [account] sent at [sentAt] is not in [seen]: a request sent again has another time. */
fun isRequestUnseen(seen: Map<String, Long>, account: AccountId, sentAt: Instant): Boolean =
    seen[account.id] != sentAt.toEpochMilliseconds()

/** What a person's relation with the local account offers the menus, in the order of the rules of friends.md §4.3. */
sealed interface RelationOption {
    data object AddFriend : RelationOption

    /** Declined their last request: Add friend is disabled until [at]. */
    data class AddFriendLater(val at: Instant) : RelationOption
    data object Withdraw : RelationOption
    data object Accept : RelationOption
    data object RemoveFriend : RelationOption
}

/** The relation action offered for [account]; null for a blocked account, which only offers Unblock. */
fun relationOption(relations: Relations, account: AccountId, now: Instant): RelationOption? = when {
    account in relations.blocked -> null
    account in relations.friends -> RelationOption.RemoveFriend
    account in relations.incoming -> RelationOption.Accept
    account in relations.outgoing -> RelationOption.Withdraw
    else -> relations.rejected[account]?.takeIf { it > now }?.let { RelationOption.AddFriendLater(it) }
        ?: RelationOption.AddFriend
}

/** The `ACTIVE` accounts other than the local one whose display name contains [query], by name; none for a blank query. */
fun searchAccounts(accounts: List<AccountView>, query: String): List<AccountView> {
    if (query.isBlank()) return emptyList()
    return accounts.filter {
        it.status == IdentityStatus.ACTIVE && !it.isLocal && it.displayName.contains(query.trim(), ignoreCase = true)
    }.sortedBy { it.displayName.lowercase() }
}
