@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.gui.state

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.yapyap.orchestrator.runtime.message.MessageSearchHit
import org.yapyap.orchestrator.runtime.message.MessageSearchPage
import org.yapyap.orchestrator.runtime.message.SearchCursor
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId

/** A [SearchController] over [messaging], in [room]. */
class SearchFixture(private val scope: TestScope) {
    val room = RoomId(Uuid.random())
    val errors = ShownTexts()
    val messaging = FakeMessagingService()
    val controller = SearchController(scope.backgroundScope, messaging, errors).also { it.setRoom(room) }

    fun hit(threadRoot: MessageId? = null) = MessageSearchHit(
        room,
        RoomFixtures.text("cat", from = AccountId("bob"), threadRoot = threadRoot),
    )

    fun cursor() = SearchCursor(Instant.fromEpochMilliseconds(0), MessageId(Uuid.random()))

    fun page(vararg hits: MessageSearchHit, next: SearchCursor? = null) =
        MessageSearchPage(hits.toList(), next, SearchTerms.of("cat"))

    /** Lets the pause after a typed query pass, and the search it starts run. */
    fun passDebounce() {
        scope.advanceTimeBy(300.milliseconds)
        scope.runCurrent()
    }

    /** Types [query] and lets its first page arrive. */
    fun search(query: String = "cat") {
        controller.setQuery(query)
        passDebounce()
    }
}
