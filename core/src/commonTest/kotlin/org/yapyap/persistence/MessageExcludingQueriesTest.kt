package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** SQL contract of `selectRoomFrontier` with an exclusion and `selectDescendantsOrSelf` (docs/modules/friends/friends.md §4.6). */
class MessageExcludingQueriesTest {

    private val world = ChatWorld()
    private val repository = world.messages
    private val room = world.room
    private val otherRoom = world.addRoom()

    @AfterTest
    fun closeDb() = world.close()

    private fun text(parents: List<MessageId> = emptyList(), in_: RoomId = room) =
        world.text(parents = parents, room = in_)

    private suspend fun frontierExcluding(excluded: DagPayload): Set<MessageId> =
        idsOf(repository.findRoomFrontier(room, excluded.messageId)).toSet()

    @Test
    fun findDescendantsOrSelf_branchingHistory_returnsTheNodeAndEveryDescendant() = runTest {
        val root = text()
        val block = text(listOf(root.messageId))
        val child = text(listOf(block.messageId))
        val grandchild = text(listOf(child.messageId))
        val sibling = text(listOf(root.messageId))
        val merge = text(listOf(grandchild.messageId, sibling.messageId))
        world.store(root, block, child, grandchild, sibling, merge)

        assertEquals(
            setOf(block, child, grandchild, merge).map { it.messageId }.toSet(),
            repository.findDescendantsOrSelf(block.messageId),
        )
    }

    @Test
    fun findDescendantsOrSelf_leaf_returnsJustItself() = runTest {
        val root = text()
        val leaf = text(listOf(root.messageId))
        world.store(root, leaf)

        assertEquals(setOf(leaf.messageId), repository.findDescendantsOrSelf(leaf.messageId))
    }

    @Test
    fun findDescendantsOrSelf_unstoredNode_isEmpty() = runTest {

        assertEquals(emptySet(), repository.findDescendantsOrSelf(MessageId(Uuid.random())))
    }

    @Test
    fun findRoomFrontier_excluding_blockNodeAtTheTip_advertisesItsParent() = runTest {
        val root = text()
        val visible = text(listOf(root.messageId))
        val block = text(listOf(visible.messageId))
        world.store(root, visible, block)

        assertEquals(setOf(visible.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_descendantsOfTheBlockNode_areNotTips() = runTest {
        val root = text()
        val visible = text(listOf(root.messageId))
        val block = text(listOf(visible.messageId))
        val after = text(listOf(block.messageId))
        val afterThat = text(listOf(after.messageId))
        world.store(root, visible, block, after, afterThat)

        assertEquals(setOf(visible.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_branchOutsideTheBlockSubtree_staysATip() = runTest {
        val root = text()
        val block = text(listOf(root.messageId))
        val blocked = text(listOf(block.messageId))
        val side = text(listOf(root.messageId))
        world.store(root, block, blocked, side)

        assertEquals(setOf(side.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_mergeOfBlockedAndVisibleBranch_isExcluded() = runTest {
        val root = text()
        val block = text(listOf(root.messageId))
        val side = text(listOf(root.messageId))
        val merge = text(listOf(block.messageId, side.messageId))
        world.store(root, block, side, merge)

        assertEquals(setOf(side.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_unverifiedOrIncompleteTips_areNotAdvertised() = runTest {
        val root = text()
        val block = text(listOf(root.messageId))
        val pending = text(listOf(root.messageId))
        val incomplete = text(listOf(root.messageId))
        world.store(root)
        world.store(block)
        world.store(pending, VerificationState.PENDING)
        world.store(incomplete, complete = false)

        assertEquals(setOf(root.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_otherRoomsMessages_areIgnored() = runTest {
        val root = text()
        val block = text(listOf(root.messageId))
        val elsewhere = text(in_ = otherRoom)
        world.store(root, block, elsewhere)

        assertEquals(setOf(root.messageId), frontierExcluding(block))
    }

    @Test
    fun findRoomFrontier_excluding_unstoredBlockNode_equalsTheOrdinaryFrontier() = runTest {
        val root = text()
        val tip = text(listOf(root.messageId))
        world.store(root, tip)

        val excluding = repository.findRoomFrontier(room, MessageId(Uuid.random()))

        assertEquals(
            repository.findRoomFrontier(room).map { it.payload.messageId },
            excluding.map { it.payload.messageId },
        )
    }
}
