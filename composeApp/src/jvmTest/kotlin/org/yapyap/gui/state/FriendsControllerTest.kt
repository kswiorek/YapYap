package org.yapyap.gui.state

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.state.RoomFixtures.account
import org.yapyap.gui.state.RoomFixtures.me
import org.yapyap.orchestrator.runtime.friend.FriendRefusal
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class FriendsControllerTest {
    private val alice = AccountId("alice")
    private val bob = AccountId("bob")
    private val accounts = MutableStateFlow(
        listOf(account(me, "Me", local = true), account(alice, "Alice"), account(bob, "Bob")),
    )
    private val service = FakeFriendService()
    private val toasts = Channel<Pair<String, ToastKind>>(Channel.UNLIMITED)

    private fun at(millis: Long) = Instant.fromEpochMilliseconds(millis)

    private class Harness(val controller: FriendsController, val prefs: UiPreferencesController)

    private fun TestScope.harness(): Harness {
        val prefs = UiPreferencesController(backgroundScope, { null }, { }, { })
        val controller = FriendsController(backgroundScope, service, accounts, prefs) { text, kind ->
            toasts.trySend(text to kind)
        }
        runCurrent()
        return Harness(controller, prefs)
    }

    /** Toast text comes from resources off the test dispatcher, so this waits in real time. */
    private suspend fun nextToast() = withContext(Dispatchers.Default) { withTimeout(10.seconds) { toasts.receive() } }

    @Test
    fun listing_followsTheRelationsAndAccounts() = runTest {
        val h = harness()
        assertEquals(FriendsListing.EMPTY, h.controller.listing.value)
        service.relations.value = Relations.EMPTY.copy(friends = setOf(alice), incoming = mapOf(bob to at(10)))
        runCurrent()
        assertEquals(listOf(alice), h.controller.listing.value.friends.map { it.accountId })
        assertEquals(listOf(bob), h.controller.listing.value.incoming.map { it.account.accountId })
    }

    @Test
    fun actions_callTheServiceOncePerAction() = runTest {
        val h = harness()
        h.controller.request(alice)
        h.controller.withdraw(alice)
        h.controller.decline(bob)
        h.controller.removeFriend(bob)
        h.controller.block(alice)
        h.controller.unblock(alice)
        runCurrent()
        assertEquals(
            listOf(
                "request" to alice, "withdraw" to alice, "decline" to bob,
                "removeFriend" to bob, "block" to alice, "unblock" to alice,
            ),
            service.calls,
        )
    }

    @Test
    fun action_refused_showsTheRefusalAsAnErrorToast() = runTest {
        val h = harness()
        service.refusal = FriendRefusal.COOLDOWN
        h.controller.request(alice)
        runCurrent()
        val (text, kind) = nextToast()
        assertEquals(ToastKind.Error, kind)
        assertTrue(text.isNotBlank())
    }

    @Test
    fun action_failing_showsAFixedErrorToast() = runTest {
        val h = harness()
        service.failure = IllegalStateException("boom")
        h.controller.block(alice)
        runCurrent()
        val (text, kind) = nextToast()
        assertEquals(ToastKind.Error, kind)
        assertTrue("boom" !in text && text.isNotBlank())
    }

    @Test
    fun dismissRejection_hidesTheNoticeAndKeepsItInThePreferences() = runTest {
        val h = harness()
        service.relations.value = Relations.EMPTY.copy(rejected = mapOf(alice to at(5000)))
        runCurrent()
        val rejected = h.controller.listing.value.rejected.single()
        h.controller.dismissRejection(rejected)
        runCurrent()
        assertEquals(emptyList(), h.controller.listing.value.rejected)
        assertEquals(mapOf("alice" to 5000L), h.prefs.prefs.value.dismissedRejections)
        // A later rejection of the same account has another date and shows again.
        service.relations.value = Relations.EMPTY.copy(rejected = mapOf(alice to at(9000)))
        runCurrent()
        assertEquals(1, h.controller.listing.value.rejected.size)
    }

    @Test
    fun dismissRejection_dropsEntriesOfAccountsNoLongerRejected() = runTest {
        val h = harness()
        h.prefs.update { it.copy(dismissedRejections = mapOf("alice" to 5000L)) }
        service.relations.value = Relations.EMPTY.copy(rejected = mapOf(bob to at(7000)))
        runCurrent()
        h.controller.dismissRejection(h.controller.listing.value.rejected.single())
        runCurrent()
        assertEquals(mapOf("bob" to 7000L), h.prefs.prefs.value.dismissedRejections)
    }

    @Test
    fun markPendingSeen_clearsTheBadgeUntilANewRequestArrives() = runTest {
        val h = harness()
        service.relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(100), bob to at(200)))
        runCurrent()
        assertEquals(2, h.controller.unseen.value)
        h.controller.markPendingSeen()
        runCurrent()
        assertEquals(0, h.controller.unseen.value)
        assertEquals(mapOf("alice" to 100L, "bob" to 200L), h.prefs.prefs.value.seenFriendRequests)
        // Alice asks again later (after a removal): a new request, unseen.
        service.relations.value = Relations.EMPTY.copy(incoming = mapOf(alice to at(900), bob to at(200)))
        runCurrent()
        assertEquals(1, h.controller.unseen.value)
    }

    @Test
    fun markPendingSeen_dropsEntriesOfRequestsNoLongerIncoming() = runTest {
        val h = harness()
        h.prefs.update { it.copy(seenFriendRequests = mapOf("alice" to 100L, "bob" to 200L)) }
        service.relations.value = Relations.EMPTY.copy(incoming = mapOf(bob to at(200)))
        runCurrent()
        h.controller.markPendingSeen()
        runCurrent()
        assertEquals(mapOf("bob" to 200L), h.prefs.prefs.value.seenFriendRequests)
    }
}
