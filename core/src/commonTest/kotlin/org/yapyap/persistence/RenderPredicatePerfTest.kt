package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Guards the render CTE against the per-(account, bit) ancestry walk: an archived room records a boundary for every
 * member at one node, and the page query must walk that node's ancestry once, not once per boundary row.
 *
 * The cost is compared with the same room of one member, so the limit holds on any machine: walking per boundary row
 * makes forty members about forty times as slow as one.
 */
class RenderPredicatePerfTest {

    private val alone = ChatWorld()
    private val crowded = ChatWorld()

    @AfterTest
    fun closeDb() {
        alone.close()
        crowded.close()
    }

    /** A long chain of messages in a room of [memberCount] members, all of them archived at its newest node. */
    private suspend fun archive(world: ChatWorld, memberCount: Int) {
        val members = listOf(world.me) + (1 until memberCount).map { AccountId("member-$it") }
        for (member in members) world.join(member)

        var previous = emptyList<MessageId>()
        repeat(NODES) {
            previous = listOf(world.store(world.text(parents = previous)).messageId)
        }
        val newest = previous.single()
        // Archived: everyone keeps READ only, and WRITE/REACT end at the archive node, so every row below it renders
        // through the ancestor walk alone.
        for (member in members) {
            world.grant(member, maskOf(AccessBit.READ))
            world.revoke(member, AccessBit.WRITE, newest)
            world.revoke(member, AccessBit.REACT, newest)
        }
    }

    /** The quickest of several reads of a page: the one least disturbed by whatever else the machine did. */
    private suspend fun pageTime(world: ChatWorld): Duration = List(RUNS) {
        val started = TimeSource.Monotonic.markNow()
        val page = world.messages.renderableMessagesInRoom(world.room, PAGE)
        val elapsed = started.elapsedNow()
        assertEquals(PAGE, page.size)
        elapsed
    }.min()

    @Test
    fun renderablePage_archivedRoomWithFortyMembers_walksTheArchiveNodeOnce() = runTest {
        archive(alone, memberCount = 1)
        archive(crowded, MEMBERS)

        val one = pageTime(alone)
        val forty = pageTime(crowded)

        assertTrue(forty < one * MAX_SLOWDOWN, "one member: $one, $MEMBERS members: $forty")
    }

    private companion object {
        const val MEMBERS = 40
        const val NODES = 2000
        const val PAGE = 50
        const val RUNS = 7
        const val MAX_SLOWDOWN = 10
    }
}
