package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.MessageSearchPage
import org.yapyap.orchestrator.runtime.message.SearchCursor
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class SearchControllerTest {
    private val room = RoomId(Uuid.random())
    private val errors = mutableListOf<String>()

    private fun TestScope.controllerOf(messaging: FakeMessagingService) =
        SearchController(backgroundScope, messaging) { errors += it }.also { it.setRoom(room) }

    private fun hit(threadRoot: MessageId? = null) = MessageSearchHit(
        room,
        MessageDisplayItem.Text(
            MessageId(Uuid.random()), AccountId("bob"), Instant.fromEpochMilliseconds(0), "cat", emptyList(),
            threadRoot = threadRoot,
        ),
    )

    private fun cursor() = SearchCursor(Instant.fromEpochMilliseconds(0), MessageId(Uuid.random()))

    private fun page(vararg hits: MessageSearchHit, next: SearchCursor? = null) =
        MessageSearchPage(hits.toList(), next, SearchTerms.of("cat"))

    @Test
    fun setQuery_searchesOnceAfterTheDebounce_withTheLatestQuery() = runTest {
        val messaging = FakeMessagingService()
        val controller = controllerOf(messaging)

        controller.setQuery("c")
        advanceTimeBy(100.milliseconds)
        controller.setQuery("cat")
        advanceTimeBy(200.milliseconds)
        runCurrent()
        assertTrue(messaging.searchCalls.isEmpty())
        assertTrue(controller.state.value.searching)

        advanceTimeBy(100.milliseconds)
        runCurrent()

        assertEquals(listOf("cat"), messaging.searchCalls.map { it.query })
        assertFalse(controller.state.value.searching)
    }

    @Test
    fun search_inThisRoomScope_passesTheRoom() = runTest {
        val messaging = FakeMessagingService()
        val controller = controllerOf(messaging)

        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals(room, messaging.searchCalls.single().roomId)
    }

    @Test
    fun setScope_toAllRooms_searchesAgainWithoutARoom() = runTest {
        val messaging = FakeMessagingService()
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        controller.setScope(SearchScope.AllRooms)
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals(listOf<RoomId?>(room, null), messaging.searchCalls.map { it.roomId })
    }

    @Test
    fun setScope_toTheSameScope_searchesNothing() = runTest {
        val messaging = FakeMessagingService()
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        controller.setScope(SearchScope.ThisRoom)
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals(1, messaging.searchCalls.size)
    }

    @Test
    fun loadMore_readsThePageAfterTheCursorAndAppendsIt() = runTest {
        val messaging = FakeMessagingService()
        val first = hit()
        val second = hit()
        val next = cursor()
        messaging.searchPage = { call -> if (call.after == null) page(first, next = next) else page(second) }
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()
        assertTrue(controller.state.value.hasMore)

        controller.loadMore()
        runCurrent()

        assertEquals(next, messaging.searchCalls.last().after)
        assertEquals(listOf(first, second), controller.state.value.hits)
        assertFalse(controller.state.value.hasMore)
        assertFalse(controller.state.value.loadingMore)
    }

    @Test
    fun loadMore_withoutAnotherPage_readsNothing() = runTest {
        val messaging = FakeMessagingService()
        messaging.searchPage = { page(hit()) }
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        controller.loadMore()
        runCurrent()

        assertEquals(1, messaging.searchCalls.size)
    }

    @Test
    fun setQuery_blank_clearsTheResultsWithoutSearching() = runTest {
        val messaging = FakeMessagingService()
        messaging.searchPage = { page(hit(), next = cursor()) }
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        controller.setQuery("  ")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        val state = controller.state.value
        assertTrue(state.hits.isEmpty())
        assertNull(state.terms)
        assertFalse(state.hasMore)
        assertFalse(state.searching)
        assertEquals(1, messaging.searchCalls.size)
    }

    @Test
    fun setQuery_whileAPageIsLoading_dropsItsResults() = runTest {
        val messaging = FakeMessagingService()
        messaging.searchPage = { page(hit(), next = cursor()) }
        val controller = controllerOf(messaging)
        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()
        controller.loadMore()

        controller.setQuery("dog")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals(1, controller.state.value.hits.size)
        assertEquals(null, messaging.searchCalls.last().after)
    }

    @Test
    fun search_ofAHitInAThread_readsThatThreadsRootOnce() = runTest {
        val messaging = FakeMessagingService()
        val root = MessageId(Uuid.random())
        messaging.messages[root] = MessageDisplayItem.Text(
            root, AccountId("bob"), Instant.fromEpochMilliseconds(0), "start", emptyList(), threadName = "Plans",
        )
        messaging.searchPage = { page(hit(root), hit(root)) }
        val controller = controllerOf(messaging)

        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals("Plans", controller.state.value.threadRoots[root]?.threadName)
        assertEquals(1, messaging.messageReads)
    }

    @Test
    fun search_thatFails_reportsItAndStopsSearching() = runTest {
        val messaging = FakeMessagingService()
        messaging.searchPage = { error("no index") }
        val controller = controllerOf(messaging)

        controller.setQuery("cat")
        advanceTimeBy(300.milliseconds)
        runCurrent()

        assertEquals(1, errors.size)
        assertFalse(controller.state.value.searching)
    }
}
