@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.friend.Relations

class FriendsControllerTest {

    private fun TestScope.fixture() = FriendsFixture(this)

    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

    @Test
    fun listing_followsTheRelationsAndAccounts() = runTest {
        val f = fixture()
        assertEquals(FriendsListing.EMPTY, f.controller.listing.value)
        f.service.relations.value = Relations.EMPTY.copy(friends = setOf(f.alice), incoming = mapOf(f.bob to at(10)))
        runCurrent()
        assertEquals(listOf(f.alice), f.controller.listing.value.friends.map { it.accountId })
        assertEquals(listOf(f.bob), f.controller.listing.value.incoming.map { it.account.accountId })
    }

    @Test
    fun actions_callTheServiceOncePerAction() = runTest {
        val f = fixture()
        f.controller.request(f.alice)
        f.controller.withdraw(f.alice)
        f.controller.decline(f.bob)
        f.controller.removeFriend(f.bob)
        f.controller.block(f.alice)
        f.controller.unblock(f.alice)
        runCurrent()
        assertEquals(
            listOf(
                "request" to f.alice, "withdraw" to f.alice, "decline" to f.bob,
                "removeFriend" to f.bob, "block" to f.alice, "unblock" to f.alice,
            ),
            f.service.calls,
        )
    }

    @Test
    fun listing_requestWithinCooldownOfLocalDecline_isHeldBackUntilItPasses() = runTest {
        val declined = at(1000)
        var now = declined + 1.days
        val clock = object : Clock {
            override fun now() = now
        }
        val f = FriendsFixture(this, clock)
        f.service.relations.value = Relations.EMPTY.copy(
            incoming = mapOf(f.alice to at(2000)),
            declined = mapOf(f.alice to declined),
        )
        runCurrent()
        assertEquals(emptyList(), f.controller.listing.value.incoming)

        now = declined + f.prefs.prefs.value.friendRequestCooldown
        f.service.relations.value = Relations.EMPTY.copy(
            incoming = mapOf(f.alice to at(2001)),
            declined = mapOf(f.alice to declined),
        )
        runCurrent()
        assertEquals(listOf(f.alice), f.controller.listing.value.incoming.map { it.account.accountId })
    }

    @Test
    fun markPendingSeen_clearsTheBadgeUntilANewRequestArrives() = runTest {
        val f = fixture()
        f.service.relations.value = Relations.EMPTY.copy(
            incoming = mapOf(f.alice to at(100), f.bob to at(200)),
        )
        runCurrent()
        assertEquals(2, f.controller.unseen.value)
        f.controller.markPendingSeen()
        runCurrent()
        assertEquals(0, f.controller.unseen.value)
        assertEquals(mapOf("alice" to 100L, "bob" to 200L), f.prefs.prefs.value.seenFriendRequests)
        // Alice asks again later (after a removal): a new request, unseen.
        f.service.relations.value = Relations.EMPTY.copy(
            incoming = mapOf(f.alice to at(900), f.bob to at(200)),
        )
        runCurrent()
        assertEquals(1, f.controller.unseen.value)
    }

    @Test
    fun markPendingSeen_dropsEntriesOfRequestsNoLongerIncoming() = runTest {
        val f = fixture()
        f.prefs.update { it.copy(seenFriendRequests = mapOf("alice" to 100L, "bob" to 200L)) }
        f.service.relations.value = Relations.EMPTY.copy(incoming = mapOf(f.bob to at(200)))
        runCurrent()
        f.controller.markPendingSeen()
        runCurrent()
        assertEquals(mapOf("bob" to 200L), f.prefs.prefs.value.seenFriendRequests)
    }
}
