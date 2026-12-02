package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class QuoteCacheTest {
    private val quotedId = MessageId(Uuid.random())

    private fun quoted() =
        MessageDisplayItem.Text(quotedId, AccountId("bob"), Instant.fromEpochMilliseconds(0), "q", emptyList())

    private fun TestScope.cacheOf(messaging: FakeMessagingService) = QuoteCache(backgroundScope, messaging)

    @Test
    fun request_readsTheMessageOnce() = runTest {
        val messaging = FakeMessagingService()
        messaging.messages[quotedId] = quoted()
        val cache = cacheOf(messaging)

        cache.request(quotedId)
        cache.request(quotedId)
        runCurrent()

        assertEquals("q", cache.fetched.value[quotedId]?.text)
        assertEquals(1, messaging.messageReads)
    }

    @Test
    fun request_ofAnUnknownMessage_recordsANullEntry() = runTest {
        val cache = cacheOf(FakeMessagingService())

        cache.request(quotedId)
        runCurrent()

        assertTrue(quotedId in cache.fetched.value)
        assertNull(cache.fetched.value[quotedId])
    }

    @Test
    fun request_beforeTheReadLands_leavesTheIdOutOfTheMap() = runTest {
        val cache = cacheOf(FakeMessagingService())

        cache.request(quotedId)

        assertTrue(cache.fetched.value.isEmpty())
    }
}
