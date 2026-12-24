package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** SQL contract of `selectRoomFrontier` with an exclusion and `selectDescendantsOrSelf` (docs/modules/friends/friends.md §4.6). */
class MessageExcludingQueriesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val room = RoomId(Uuid.random())
    private val otherRoom = RoomId(Uuid.random())
    private var tick = 0L

    private fun text(parents: List<MessageId> = emptyList(), in_: RoomId = room) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = in_,
        senderAccountId = FixtureAccountId,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(++tick),
        text = "m$tick",
    )

    private suspend fun openRepository(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedRoom(db, room)
        seedRoom(db, otherRoom)
        return DefaultMessageRepository(db)
    }

    private suspend fun store(
        repository: DefaultMessageRepository,
        payload: DagPayload,
        state: VerificationState = VerificationState.VERIFIED,
        ancestryComplete: Boolean = true,
    ) {
        repository.insert(payload, isOrphaned = false, ancestryComplete = ancestryComplete, verificationState = state)
    }

    private suspend fun frontierExcluding(
        repository: DefaultMessageRepository,
        excluded: DagPayload,
    ): Set<MessageId> =
        repository.findRoomFrontier(room, excluded.messageId).map { it.payload.messageId }.toSet()

    @Test
    fun findDescendantsOrSelf_branchingHistory_returnsTheNodeAndEveryDescendant() = runTest {
        val repository = openRepository()
        val root = text()
        val block = text(listOf(root.messageId))
        val child = text(listOf(block.messageId))
        val grandchild = text(listOf(child.messageId))
        val sibling = text(listOf(root.messageId))
        val merge = text(listOf(grandchild.messageId, sibling.messageId))
        listOf(root, block, child, grandchild, sibling, merge).forEach { store(repository, it) }

        assertEquals(
            setOf(block, child, grandchild, merge).map { it.messageId }.toSet(),
            repository.findDescendantsOrSelf(block.messageId),
        )
    }

    @Test
    fun findDescendantsOrSelf_leaf_returnsJustItself() = runTest {
        val repository = openRepository()
        val root = text()
        val leaf = text(listOf(root.messageId))
        listOf(root, leaf).forEach { store(repository, it) }

        assertEquals(setOf(leaf.messageId), repository.findDescendantsOrSelf(leaf.messageId))
    }

    @Test
    fun findDescendantsOrSelf_unstoredNode_isEmpty() = runTest {
        val repository = openRepository()

        assertEquals(emptySet(), repository.findDescendantsOrSelf(MessageId(Uuid.random())))
    }

    @Test
    fun findRoomFrontier_excluding_blockNodeAtTheTip_advertisesItsParent() = runTest {
        val repository = openRepository()
        val root = text()
        val visible = text(listOf(root.messageId))
        val block = text(listOf(visible.messageId))
        listOf(root, visible, block).forEach { store(repository, it) }

        assertEquals(setOf(visible.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_descendantsOfTheBlockNode_areNotTips() = runTest {
        val repository = openRepository()
        val root = text()
        val visible = text(listOf(root.messageId))
        val block = text(listOf(visible.messageId))
        val after = text(listOf(block.messageId))
        val afterThat = text(listOf(after.messageId))
        listOf(root, visible, block, after, afterThat).forEach { store(repository, it) }

        assertEquals(setOf(visible.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_branchOutsideTheBlockSubtree_staysATip() = runTest {
        val repository = openRepository()
        val root = text()
        val block = text(listOf(root.messageId))
        val blocked = text(listOf(block.messageId))
        val side = text(listOf(root.messageId))
        listOf(root, block, blocked, side).forEach { store(repository, it) }

        assertEquals(setOf(side.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_mergeOfBlockedAndVisibleBranch_isExcluded() = runTest {
        val repository = openRepository()
        val root = text()
        val block = text(listOf(root.messageId))
        val side = text(listOf(root.messageId))
        val merge = text(listOf(block.messageId, side.messageId))
        listOf(root, block, side, merge).forEach { store(repository, it) }

        assertEquals(setOf(side.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_unverifiedOrIncompleteTips_areNotAdvertised() = runTest {
        val repository = openRepository()
        val root = text()
        val block = text(listOf(root.messageId))
        val pending = text(listOf(root.messageId))
        val incomplete = text(listOf(root.messageId))
        store(repository, root)
        store(repository, block)
        store(repository, pending, VerificationState.PENDING)
        store(repository, incomplete, ancestryComplete = false)

        assertEquals(setOf(root.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_otherRoomsMessages_areIgnored() = runTest {
        val repository = openRepository()
        val root = text()
        val block = text(listOf(root.messageId))
        val elsewhere = text(in_ = otherRoom)
        listOf(root, block, elsewhere).forEach { store(repository, it) }

        assertEquals(setOf(root.messageId), frontierExcluding(repository, block))
    }

    @Test
    fun findRoomFrontier_excluding_unstoredBlockNode_equalsTheOrdinaryFrontier() = runTest {
        val repository = openRepository()
        val root = text()
        val tip = text(listOf(root.messageId))
        listOf(root, tip).forEach { store(repository, it) }

        val excluding = repository.findRoomFrontier(room, MessageId(Uuid.random()))

        assertEquals(
            repository.findRoomFrontier(room).map { it.payload.messageId },
            excluding.map { it.payload.messageId },
        )
    }
}
