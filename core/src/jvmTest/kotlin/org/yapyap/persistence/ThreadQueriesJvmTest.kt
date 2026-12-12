package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.MessageCursor
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

/**
 * SQL contract for threads: the main chat page leaves thread messages out, a thread page holds
 * only its own messages, and the summaries count the visible ones with the thread's title.
 */
class ThreadQueriesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val room = RoomId(Uuid.random())

    private fun text(
        tick: Long,
        threadRoot: MessageId? = null,
        threadName: String? = null,
        replyTo: MessageId? = null,
    ) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = FixtureAccountId,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(tick),
        text = "m$tick",
        replyTo = replyTo,
        threadRoot = threadRoot,
        threadName = threadName,
    )

    private suspend fun setUp(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        val rooms = DefaultRoomRepository(db)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "threads")
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, FixtureAccountId)
        return DefaultMessageRepository(db)
    }

    private suspend fun DefaultMessageRepository.seed(
        msg: DagPayload.Text,
        state: VerificationState = VerificationState.VERIFIED,
    ) = insert(msg, isOrphaned = false, ancestryComplete = true, verificationState = state)

    @Test
    fun renderablePage_threadMessages_areLeftOutOfTheMainChat() = runTest {
        val messages = setUp()
        val root = text(1L)
        val inThread = text(2L, threadRoot = root.messageId, threadName = "plan")
        val reply = text(3L, replyTo = root.messageId)
        listOf(root, inThread, reply).forEach { messages.seed(it) }

        val page = messages.renderableMessagesInRoom(room, 10)

        assertEquals(listOf(reply.messageId, root.messageId), page.map { it.payload.messageId })
    }

    @Test
    fun renderableThreadMessages_holdsOnlyThatThread_newestFirst_withCursor() = runTest {
        val messages = setUp()
        val root = text(1L)
        val other = text(2L)
        val a = text(3L, threadRoot = root.messageId)
        val b = text(4L, threadRoot = root.messageId)
        val elsewhere = text(5L, threadRoot = other.messageId)
        listOf(root, other, a, b, elsewhere).forEach { messages.seed(it) }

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
        val messages = setUp()
        val first = text(1L)
        val second = text(2L)
        messages.seed(first)
        messages.seed(second)
        messages.seed(text(3L, threadRoot = first.messageId, threadName = "First thread"))
        messages.seed(text(4L, threadRoot = first.messageId, threadName = "Renamed later"))
        messages.seed(text(5L, threadRoot = first.messageId), VerificationState.REJECTED)
        messages.seed(text(6L, threadRoot = second.messageId))
        messages.seed(text(9L, threadRoot = second.messageId))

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
