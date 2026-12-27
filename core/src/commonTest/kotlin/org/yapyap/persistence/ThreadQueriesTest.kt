package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * SQL contract for threads: the main chat page leaves thread messages out, a thread page holds
 * only its own messages, and the summaries count the visible ones with the thread's title.
 */
class ThreadQueriesTest {

    private val world = ChatWorld()
    private val messages = world.messages
    private val room = world.room

    @AfterTest
    fun closeDb() = world.close()

    @Test
    fun renderablePage_threadMessages_areLeftOutOfTheMainChat() = runTest {
        world.join()
        val root = world.text(at = 1L)
        val inThread = world.text(at = 2L, threadRoot = root.messageId, threadName = "plan")
        val reply = world.text(at = 3L, replyTo = root.messageId)
        world.store(root, inThread, reply)

        val page = messages.renderableMessagesInRoom(room, 10)

        assertEquals(listOf(reply.messageId, root.messageId), page.map { it.payload.messageId })
    }

    @Test
    fun renderableThreadMessages_holdsOnlyThatThread_newestFirst_withCursor() = runTest {
        world.join()
        val root = world.text(at = 1L)
        val other = world.text(at = 2L)
        val a = world.text(at = 3L, threadRoot = root.messageId)
        val b = world.text(at = 4L, threadRoot = root.messageId)
        val elsewhere = world.text(at = 5L, threadRoot = other.messageId)
        world.store(root, other, a, b, elsewhere)

        val first = messages.renderableThreadMessages(room, root.messageId, limit = 1)
        assertEquals(listOf(b.messageId), first.map { it.payload.messageId })
        val older = messages.renderableThreadMessages(
            room, root.messageId, limit = 10,
            cursor = MessageCursor(b.createdAt, b.messageId),
        )
        assertEquals(listOf(a.messageId), older.map { it.payload.messageId })
    }

    @Test
    fun threadSummaries_countVisibleMessages_nameFromTheEarliestNamingOne_latestFirst() = runTest {
        world.join()
        val first = world.text(at = 1L)
        val second = world.text(at = 2L)
        world.store(first, second)
        world.store(world.text(at = 3L, threadRoot = first.messageId, threadName = "First thread"))
        world.store(world.text(at = 4L, threadRoot = first.messageId, threadName = "Renamed later"))
        world.store(world.text(at = 5L, threadRoot = first.messageId), VerificationState.REJECTED)
        world.store(world.text(at = 6L, threadRoot = second.messageId))
        world.store(world.text(at = 9L, threadRoot = second.messageId))

        val all = messages.threadSummaries(room)

        assertEquals(listOf(second.messageId, first.messageId), all.map { it.rootId })
        val (latest, earlier) = all
        assertEquals(2, latest.replyCount)
        assertEquals(epochSeconds(9L), latest.lastActivity)
        assertNull(latest.name)
        assertEquals(2, earlier.replyCount, "a rejected message is not counted")
        assertEquals("First thread", earlier.name)
        assertEquals(listOf(first.messageId), messages.threadSummaries(room, first.messageId).map { it.rootId })
    }
}
