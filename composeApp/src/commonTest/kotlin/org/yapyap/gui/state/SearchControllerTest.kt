@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

class SearchControllerTest {

    private fun TestScope.fixture() = SearchFixture(this)

    @Test
    fun setQuery_searchesOnceAfterTheDebounce_withTheLatestQuery() = runTest {
        val f = fixture()

        f.controller.setQuery("c")
        advanceTimeBy(100.milliseconds)
        f.controller.setQuery("cat")
        advanceTimeBy(200.milliseconds)
        runCurrent()
        assertTrue(f.messaging.searchCalls.isEmpty())
        assertTrue(f.controller.state.value.searching)

        advanceTimeBy(100.milliseconds)
        runCurrent()

        assertEquals(listOf("cat"), f.messaging.searchCalls.map { it.query })
        assertFalse(f.controller.state.value.searching)
    }

    @Test
    fun search_inThisRoomScope_passesTheRoom() = runTest {
        val f = fixture()

        f.search()

        assertEquals(f.room, f.messaging.searchCalls.single().roomId)
    }

    @Test
    fun setScope_toAllRooms_searchesAgainWithoutARoom() = runTest {
        val f = fixture()
        f.search()

        f.controller.setScope(SearchScope.AllRooms)
        f.passDebounce()

        assertEquals(listOf<RoomId?>(f.room, null), f.messaging.searchCalls.map { it.roomId })
    }

    @Test
    fun setScope_toTheSameScope_searchesNothing() = runTest {
        val f = fixture()
        f.search()

        f.controller.setScope(SearchScope.ThisRoom)
        f.passDebounce()

        assertEquals(1, f.messaging.searchCalls.size)
    }

    @Test
    fun loadMore_readsThePageAfterTheCursorAndAppendsIt() = runTest {
        val f = fixture()
        val first = f.hit()
        val second = f.hit()
        val next = f.cursor()
        f.messaging.searchPage = { call -> if (call.after == null) f.page(first, next = next) else f.page(second) }
        f.search()
        assertTrue(f.controller.state.value.hasMore)

        f.controller.loadMore()
        runCurrent()

        assertEquals(next, f.messaging.searchCalls.last().after)
        assertEquals(listOf(first, second), f.controller.state.value.hits)
        assertFalse(f.controller.state.value.hasMore)
        assertFalse(f.controller.state.value.loadingMore)
    }

    @Test
    fun loadMore_withoutAnotherPage_readsNothing() = runTest {
        val f = fixture()
        f.messaging.searchPage = { f.page(f.hit()) }
        f.search()

        f.controller.loadMore()
        runCurrent()

        assertEquals(1, f.messaging.searchCalls.size)
    }

    @Test
    fun setQuery_blank_clearsTheResultsWithoutSearching() = runTest {
        val f = fixture()
        f.messaging.searchPage = { f.page(f.hit(), next = f.cursor()) }
        f.search()

        f.controller.setQuery("  ")
        f.passDebounce()

        val state = f.controller.state.value
        assertTrue(state.hits.isEmpty())
        assertNull(state.terms)
        assertFalse(state.hasMore)
        assertFalse(state.searching)
        assertEquals(1, f.messaging.searchCalls.size)
    }

    @Test
    fun setQuery_whileAPageIsLoading_dropsItsResults() = runTest {
        val f = fixture()
        val cat = CompletableDeferred<Unit>()
        val dogHit = f.hit()
        f.messaging.searchPage = { call ->
            if (call.query == "cat") {
                cat.await()
                f.page(f.hit())
            } else {
                f.page(dogHit)
            }
        }
        f.search("cat")

        f.search("dog")
        cat.complete(Unit)
        runCurrent()

        assertEquals(listOf(dogHit), f.controller.state.value.hits)
    }

    @Test
    fun setQuery_whileTheNextPageIsLoading_dropsItAndStartsAtTheFirstPage() = runTest {
        val f = fixture()
        val later = CompletableDeferred<Unit>()
        val dogHit = f.hit()
        f.messaging.searchPage = { call ->
            when {
                call.after != null -> {
                    later.await()
                    f.page(f.hit())
                }
                call.query == "cat" -> f.page(f.hit(), next = f.cursor())
                else -> f.page(dogHit)
            }
        }
        f.search("cat")
        f.controller.loadMore()
        runCurrent()

        f.search("dog")
        later.complete(Unit)
        runCurrent()

        assertEquals(listOf(dogHit), f.controller.state.value.hits)
        assertNull(f.messaging.searchCalls.last().after)
        assertFalse(f.controller.state.value.loadingMore)
    }

    @Test
    fun search_ofAHitInAThread_readsThatThreadsRootOnce() = runTest {
        val f = fixture()
        val root = MessageId(Uuid.random())
        f.messaging.messages[root] = MessageDisplayItem.Text(
            root, AccountId("bob"), Instant.fromEpochMilliseconds(0), "start", emptyList(), threadName = "Plans",
        )
        f.messaging.searchPage = { f.page(f.hit(root), f.hit(root)) }

        f.search()

        assertEquals("Plans", f.controller.state.value.threadRoots[root]?.threadName)
        assertEquals(1, f.messaging.messageReads)
    }
}
