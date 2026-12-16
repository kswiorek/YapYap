package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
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
import kotlin.test.assertTrue
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * Guards the render CTE against the per-(account, bit) ancestry walk: an archived room records a boundary for every
 * member at one node, and the page query must walk that node's ancestry once, not once per boundary row.
 */
class RenderPredicatePerfJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    @Test
    fun renderablePage_archivedRoomWithFortyMembers_walksTheArchiveNodeOnce() = runTest {
        val room = RoomId(Uuid.random())
        val db = openMemoryDatabase().also { connection = it }.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        val identities = DefaultIdentityStore(db, DeviceType.DESKTOP)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "archived")
        val members = listOf(FixtureAccountId) + (1 until MEMBERS).map { AccountId("member-$it") }
        for (member in members) {
            if (member != FixtureAccountId) {
                identities.upsertChainAccount(member, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, member.id)
            }
            rooms.upsertMember(room, member, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        }

        var previous = emptyList<MessageId>()
        var tick = 10L
        repeat(NODES) {
            val node = DagPayload.Text(
                messageId = MessageId(Uuid.random()),
                roomId = room,
                senderAccountId = FixtureAccountId,
                authorDeviceId = FixtureDevicePeerId,
                prevIds = previous,
                createdAt = epochSeconds(tick++),
                text = "node",
                threadRoot = null,
            )
            messages.insert(
                node,
                isOrphaned = false,
                ancestryComplete = true,
                verificationState = VerificationState.VERIFIED
            )
            previous = listOf(node.messageId)
        }
        val archive = previous.single()
        // Archived: everyone keeps READ only, and WRITE/REACT end at the archive node, so every row below it renders
        // through the ancestor walk alone.
        for (member in members) {
            seedAccess(db, room, member, AccessBit.READ.mask())
            seedBoundary(db, room, member, AccessBit.WRITE, archive)
            seedBoundary(db, room, member, AccessBit.REACT, archive)
        }

        val started = TimeSource.Monotonic.markNow()
        val page = messages.renderableMessagesInRoom(room, PAGE)
        val elapsed = started.elapsedNow()

        assertEquals(PAGE, page.size)
        assertTrue(elapsed.inWholeMilliseconds < BOUND_MILLIS, "page took $elapsed")
    }

    private fun AccessBit.mask(): Int = 1 shl index

    private companion object {
        const val MEMBERS = 40
        const val NODES = 2000
        const val PAGE = 50
        const val BOUND_MILLIS = 2000
    }
}
