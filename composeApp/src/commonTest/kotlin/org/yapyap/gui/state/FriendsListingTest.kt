package org.yapyap.gui.state

import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

class FriendsListingTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val carol = AccountId("carol")
    private val dave = AccountId("dave")
    private val removed = AccountId("removed")
    private val accounts = listOf(
        account(me, "Me", local = true),
        account(alice, "Alice", online = true),
        account(bob, "bob"),
        account(carol, "Carol", online = true),
        account(dave, "Dave"),
        account(removed, "Removed", status = IdentityStatus.BANNED),
    )
    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

    private fun ids(list: List<org.yapyap.orchestrator.runtime.identity.AccountView>) = list.map { it.accountId.id }

    @Test
    fun friendsListing_friendsByNameAndOnlineAmongThem() {
        val listing = friendsListing(Relations.EMPTY.copy(friends = setOf(carol, bob, alice)), accounts, emptyList())
        assertEquals(listOf("alice", "bob", "carol"), ids(listing.friends))
        assertEquals(listOf("alice", "carol"), ids(listing.online))
    }

    @Test
    fun friendsListing_incomingNewestFirst_outgoingAndBlocked() {
        val relations = Relations.EMPTY.copy(
            incoming = mapOf(alice to at(100), bob to at(300)),
            outgoing = setOf(carol),
            blocked = setOf(dave),
        )
        val listing = friendsListing(relations, accounts, emptyList())
        assertEquals(listOf("bob", "alice"), listing.incoming.map { it.account.accountId.id })
        assertEquals(listOf("carol"), ids(listing.outgoing))
        assertEquals(listOf("dave"), ids(listing.blocked))
        assertEquals(3, listing.pendingCount)
    }

    @Test
    fun friendsListing_accountsNotActiveNotKnownOrLocal_areNotListed() {
        val relations = Relations.EMPTY.copy(
            friends = setOf(removed, me, AccountId("stranger")),
            incoming = mapOf(removed to at(1)),
        )
        val listing = friendsListing(relations, accounts, emptyList())
        assertEquals(FriendsListing.EMPTY, listing)
    }

    @Test
    fun friendsListing_dismissedRejection_hidesOnlyThatRejection() {
        val relations = Relations.EMPTY.copy(rejected = mapOf(alice to at(5000), bob to at(6000)))
        val dismissed = listOf(rejectionKey(alice, at(5000)))
        assertEquals(listOf("bob"), friendsListing(relations, accounts, dismissed).rejected.map { it.account.accountId.id })
        // The same account rejecting again has another date, so the notice shows anew.
        val again = Relations.EMPTY.copy(rejected = mapOf(alice to at(9000)))
        assertEquals(listOf("alice"), friendsListing(again, accounts, dismissed).rejected.map { it.account.accountId.id })
    }

    @Test
    fun unseenRequestCount_countsRequestsNotShownWithTheirSendTime() {
        val relations = Relations.EMPTY.copy(incoming = mapOf(alice to at(100), bob to at(300)))
        val listing = friendsListing(relations, accounts, emptyList())
        assertEquals(2, unseenRequestCount(listing, emptyMap()))
        assertEquals(1, unseenRequestCount(listing, mapOf("alice" to 100L, "bob" to 250L)))
        assertEquals(0, unseenRequestCount(listing, mapOf("alice" to 100L, "bob" to 300L)))
    }

    @Test
    fun relationOption_followsTheRelationInOrder() {
        val now = at(1000)
        val relations = Relations.EMPTY.copy(
            friends = setOf(alice),
            incoming = mapOf(bob to at(1)),
            outgoing = setOf(carol),
            blocked = setOf(dave),
            rejected = mapOf(removed to at(5000)),
        )
        assertEquals(RelationOption.RemoveFriend, relationOption(relations, alice, now))
        assertEquals(RelationOption.Accept, relationOption(relations, bob, now))
        assertEquals(RelationOption.Withdraw, relationOption(relations, carol, now))
        assertNull(relationOption(relations, dave, now))
        assertEquals(RelationOption.AddFriendLater(at(5000)), relationOption(relations, removed, now))
        assertEquals(RelationOption.AddFriend, relationOption(relations, AccountId("other"), now))
    }

    @Test
    fun relationOption_cooldownPassed_offersAddFriendAgain() {
        val relations = Relations.EMPTY.copy(rejected = mapOf(alice to at(500)))
        assertEquals(RelationOption.AddFriend, relationOption(relations, alice, at(1000)))
    }

    @Test
    fun searchAccounts_activeOthersContainingTheText_byName() {
        assertEquals(listOf("alice"), ids(searchAccounts(accounts, "ALI")))
        assertEquals(emptyList(), ids(searchAccounts(accounts, "Me")))
        assertEquals(emptyList(), ids(searchAccounts(accounts, "Removed")))
        assertTrue(searchAccounts(accounts, "  ").isEmpty())
    }

    @Test
    fun offersFromUnblocked_dropsOffersOfBlockedInviters() {
        fun offer(inviter: AccountId) =
            SpaceOfferView(SpaceId(RoomId(Uuid.random())), inviter, null, at(0), joining = false)
        val offers = listOf(offer(alice), offer(bob))
        assertEquals(listOf(offers[1]), offersFromUnblocked(offers, setOf(alice)))
        assertEquals(offers, offersFromUnblocked(offers, emptySet()))
    }
}
