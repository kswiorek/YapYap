package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.DagPayload
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** SQL contract of `selectAncestorClosure`: a node's ancestors, inclusive, minus those of the excluded node. */
class AncestorClosureTest {

    private val world = ChatWorld()

    @AfterTest
    fun closeDb() = world.close()

    private fun text(parents: List<MessageId> = emptyList()) = world.text(parents = parents)

    private suspend fun closure(node: DagPayload.Text, excluding: DagPayload.Text?) =
        idsOf(world.messages.findAncestorClosure(node.messageId, excluding?.messageId)).toSet()

    @Test
    fun findAncestorClosure_noExclusion_returnsTheNodeAndAllItsAncestors() = runTest {
        val root = text()
        val left = text(listOf(root.messageId))
        val right = text(listOf(root.messageId))
        val merge = text(listOf(left.messageId, right.messageId))
        val unrelated = text(listOf(root.messageId))
        listOf(root, left, right, merge, unrelated).forEach { world.store(it) }

        val closure = closure(merge, null)

        assertEquals(setOf(root, left, right, merge).map { it.messageId }.toSet(), closure)
    }

    @Test
    fun findAncestorClosure_withExclusion_dropsTheExcludedNodesClosure() = runTest {
        val root = text()
        val shared = text(listOf(root.messageId))
        val removal = text(listOf(shared.messageId))
        val side = text(listOf(shared.messageId))
        val readd = text(listOf(removal.messageId, side.messageId))
        listOf(root, shared, removal, side, readd).forEach { world.store(it) }

        val closure = closure(readd, removal)

        assertEquals(setOf(side.messageId, readd.messageId), closure)
    }
}
