package org.yapyap.gui.state

import org.yapyap.gui.prefs.UiPreferences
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class FriendsListingTest {
    private val cooldown = UiPreferences().friendRequestCooldown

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
        val relations = Relations.EMPTY.copy(friends = setOf(carol, bob, alice))
        val listing = friendsListing(relations, accounts, at(0), cooldown)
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
        val listing = friendsListing(relations, accounts, at(0), cooldown)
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
        val listing = friendsListing(relations, accounts, at(0), cooldown)
        assertEquals(FriendsListing.EMPTY, listing)
    }

    @Test
    fun friendsListing_rejected_carriesDeclineTimeByName() {
        val relations = Relations.EMPTY.copy(rejected = mapOf(bob to at(6000), alice to at(5000)))
        val rejected = friendsListing(relations, accounts, at(0), cooldown).rejected
        assertEquals(listOf("alice", "bob"), rejected.map { it.account.accountId.id })
        assertEquals(listOf(at(5000), at(6000)), rejected.map { it.declinedAt })
    }

    @Test
    fun shownIncoming_withinCooldownOfLocalDecline_hidesRequest() {
        val declined = at(1000)
        val relations = Relations.EMPTY.copy(
            incoming = mapOf(alice to at(2000), bob to at(2000)),
            declined = mapOf(alice to declined),
        )
        assertEquals(setOf(bob), shownIncoming(relations, declined + cooldown - 1.milliseconds, cooldown).keys)
    }

    @Test
    fun shownIncoming_atCooldownEnd_showsRequest() {
        val declined = at(1000)
        val relations = Relations.EMPTY.copy(
            incoming = mapOf(alice to at(2000)),
            declined = mapOf(alice to declined),
        )
        assertEquals(setOf(alice), shownIncoming(relations, declined + cooldown, cooldown).keys)
    }

    @Test
    fun friendsListing_heldBackRequest_isNotListed() {
        val relations = Relations.EMPTY.copy(
            incoming = mapOf(alice to at(2000)),
            declined = mapOf(alice to at(1000)),
        )
        assertEquals(emptyList(), friendsListing(relations, accounts, at(5000), cooldown).incoming)
    }

    @Test
    fun unseenRequestCount_countsRequestsNotShownWithTheirSendTime() {
        val relations = Relations.EMPTY.copy(incoming = mapOf(alice to at(100), bob to at(300)))
        val listing = friendsListing(relations, accounts, at(0), cooldown)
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
        assertEquals(RelationOption.RemoveFriend, relationOption(relations, alice, now, cooldown))
        assertEquals(RelationOption.Accept, relationOption(relations, bob, now, cooldown))
        assertEquals(RelationOption.Withdraw, relationOption(relations, carol, now, cooldown))
        assertNull(relationOption(relations, dave, now, cooldown))
        assertEquals(RelationOption.AddFriend, relationOption(relations, removed, now, cooldown))
        assertEquals(RelationOption.AddFriend, relationOption(relations, AccountId("other"), now, cooldown))
    }

    @Test
    fun relationOption_requestHeldBackByCooldown_offersAddFriend() {
        val relations = Relations.EMPTY.copy(incoming = mapOf(alice to at(2000)), declined = mapOf(alice to at(1000)))
        assertEquals(RelationOption.AddFriend, relationOption(relations, alice, at(5000), cooldown))
    }

    @Test
    fun relationOption_requestAfterCooldown_offersAccept() {
        val relations = Relations.EMPTY.copy(incoming = mapOf(alice to at(2000)), declined = mapOf(alice to at(1000)))
        assertEquals(RelationOption.Accept, relationOption(relations, alice, at(1000) + cooldown, cooldown))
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
