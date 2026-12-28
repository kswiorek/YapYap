package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** A friend request to the local account, with when it was sent. */
data class IncomingRequest(val account: AccountView, val sentAt: Instant)

/** A request of the local account that [account] declined at [declinedAt]. */
data class RejectedRequest(val account: AccountView, val declinedAt: Instant)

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
 * The incoming requests shown at [now]: one from an account the local account declined less than [cooldown] ago
 * ([requestCooldown]) is held back until then.
 */
fun shownIncoming(relations: Relations, now: Instant, cooldown: Duration): Map<AccountId, Instant> =
    relations.incoming.filterKeys { account ->
        relations.declined[account]?.let { now < it + cooldown } != true
    }

/** What the friends home lists at [now] for [relations] and [accounts]. */
fun friendsListing(
    relations: Relations,
    accounts: List<AccountView>,
    now: Instant,
    cooldown: Duration,
): FriendsListing {
    val shown = accounts.filter { it.status == IdentityStatus.ACTIVE && !it.isLocal }.associateBy { it.accountId }
    val byName = compareBy<AccountView> { it.displayName.lowercase() }
    fun listed(ids: Set<AccountId>) = ids.mapNotNull(shown::get).sortedWith(byName)
    return FriendsListing(
        friends = listed(relations.friends),
        incoming = shownIncoming(relations, now, cooldown)
            .mapNotNull { (id, sentAt) -> shown[id]?.let { IncomingRequest(it, sentAt) } }
            .sortedByDescending { it.sentAt },
        outgoing = listed(relations.outgoing),
        rejected = relations.rejected.mapNotNull { (id, at) -> shown[id]?.let { RejectedRequest(it, at) } }
            .sortedWith(compareBy { it.account.displayName.lowercase() }),
        blocked = listed(relations.blocked),
    )
}

/** How many days a request sent again after a decline is held back when the user never chose. */
const val DEFAULT_REQUEST_COOLDOWN_DAYS = 30

/** The days the user can choose. */
val REQUEST_COOLDOWN_DAYS = 0..365

/** How long a request sent again after a decline is held back (docs/modules/friends/friends.md §4.4). */
fun requestCooldown(settings: AccountSettings?): Duration =
    (settings?.friendRequestCooldownDays ?: DEFAULT_REQUEST_COOLDOWN_DAYS).days

/** How many incoming requests the Pending tab has not shown yet: one a seen account sent again counts anew. */
fun unseenRequestCount(listing: FriendsListing, seen: Map<AccountId, Instant>): Int =
    listing.incoming.count { isRequestUnseen(seen, it.account.accountId, it.sentAt) }

/** Whether the request of [account] sent at [sentAt] is not in [seen]: a request sent again has another time. */
fun isRequestUnseen(seen: Map<AccountId, Instant>, account: AccountId, sentAt: Instant): Boolean =
    seen[account]?.toEpochMilliseconds() != sentAt.toEpochMilliseconds()

/** What a person's relation with the local account offers the menus, in the order of the rules of friends.md §4.3. */
sealed interface RelationOption {
    data object AddFriend : RelationOption
    data object Withdraw : RelationOption
    data object Accept : RelationOption
    data object RemoveFriend : RelationOption
}

/**
 * The relation action offered for [account] at [now]; null for a blocked account, which only offers Unblock. A request
 * held back by the cooldown offers Add friend, which accepts it.
 */
fun relationOption(
    relations: Relations,
    account: AccountId,
    now: Instant,
    cooldown: Duration,
): RelationOption? = when {
    account in relations.blocked -> null
    account in relations.friends -> RelationOption.RemoveFriend
    account in shownIncoming(relations, now, cooldown) -> RelationOption.Accept
    account in relations.outgoing -> RelationOption.Withdraw
    else -> RelationOption.AddFriend
}

/** The `ACTIVE` accounts other than the local one whose display name contains [query], by name; none for a blank query. */
fun searchAccounts(accounts: List<AccountView>, query: String): List<AccountView> {
    if (query.isBlank()) return emptyList()
    return accounts.filter {
        it.status == IdentityStatus.ACTIVE && !it.isLocal && it.displayName.contains(query.trim(), ignoreCase = true)
    }.sortedBy { it.displayName.lowercase() }
}
