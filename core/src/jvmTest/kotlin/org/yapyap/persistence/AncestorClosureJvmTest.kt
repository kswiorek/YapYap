package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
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
import kotlin.uuid.Uuid

/** SQL contract of `selectAncestorClosure`: a node's ancestors, inclusive, minus those of the excluded node. */
class AncestorClosureJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val room = RoomId(Uuid.random())
    private var tick = 0L

    private fun text(parents: List<MessageId> = emptyList()) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = FixtureAccountId,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(++tick),
        text = "m$tick",
    )

    private suspend fun setUp(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        val rooms = DefaultRoomRepository(db)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "closure")
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, FixtureAccountId)
        return DefaultMessageRepository(db)
    }

    private suspend fun DefaultMessageRepository.seed(payload: DagPayload.Text) =
        insert(payload, isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED)

    private suspend fun DefaultMessageRepository.closure(node: DagPayload.Text, excluding: DagPayload.Text?) =
        findAncestorClosure(node.messageId, excluding?.messageId).map { it.payload.messageId }.toSet()

    @Test
    fun findAncestorClosure_noExclusion_returnsTheNodeAndAllItsAncestors() = runTest {
        val messages = setUp()
        val root = text()
        val left = text(listOf(root.messageId))
        val right = text(listOf(root.messageId))
        val merge = text(listOf(left.messageId, right.messageId))
        val unrelated = text(listOf(root.messageId))
        listOf(root, left, right, merge, unrelated).forEach { messages.seed(it) }

        val closure = messages.closure(merge, null)

        assertEquals(setOf(root, left, right, merge).map { it.messageId }.toSet(), closure)
    }

    @Test
    fun findAncestorClosure_withExclusion_dropsTheExcludedNodesClosure() = runTest {
        val messages = setUp()
        val root = text()
        val shared = text(listOf(root.messageId))
        val removal = text(listOf(shared.messageId))
        val side = text(listOf(shared.messageId))
        val readd = text(listOf(removal.messageId, side.messageId))
        listOf(root, shared, removal, side, readd).forEach { messages.seed(it) }

        val closure = messages.closure(readd, removal)

        assertEquals(setOf(side.messageId, readd.messageId), closure)
    }
}
