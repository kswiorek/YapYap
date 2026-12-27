package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.MessageMark
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** The reaction / pin winner table against real SQLite: one winner per group, whatever the arrival order. */
class MessageReactionsTest {

    private val roomId = RoomId(Uuid.random())
    private var world = ChatWorld(roomId)
    private val messages get() = world.messages
    private val room get() = world.room
    private val alice = FixtureAccountId
    private val bob = AccountId("bob-account")
    private val target = id(900)
    private val otherTarget = id(901)

    @AfterTest
    fun closeDb() = world.close()

    private fun id(n: Int) = MessageId(Uuid.parse("00000000-0000-4000-8000-${n.toString().padStart(12, '0')}"))

    private fun reaction(
        n: Int,
        op: MarkOp,
        prev: List<Int> = emptyList(),
        sender: AccountId = alice,
        on: MessageId = target,
        key: String = "up",
    ) = world.reaction(on, sender, prev.map { id(it) }, key, op, at = n.toLong(), id = id(n))

    private fun pin(
        n: Int,
        op: MarkOp,
        prev: List<Int> = emptyList(),
        sender: AccountId = alice,
        on: MessageId = target,
    ) = world.pin(on, sender, prev.map { id(it) }, op, at = n.toLong(), id = id(n))

    private suspend fun join() {
        world.join(alice)
        world.join(bob)
    }

    /** An empty world with the same room, for another arrival order. */
    private suspend fun startOver() {
        world.close()
        world = ChatWorld(roomId)
        join()
    }

    /** The text message [target] itself, so the pinned list has a renderable message to show. */
    private fun targetText() = world.text(bob, id = target, at = 0, body = "pin me")

    private suspend fun pinned(): List<MessageId> = idsOf(messages.pinnedMessages(room))

    private suspend fun put(
        node: DagPayload,
        state: VerificationState = VerificationState.VERIFIED,
        complete: Boolean = true,
    ) {
        world.store(node, state, complete = complete)
    }

    /** Every `message_reactions` row as text, sorted: the table's whole content. */
    private fun table(): List<String> = world.rows(
        "SELECT room_id, target_id, payload_type, mark_key, author_account_id, winner_node_id, op " +
                "FROM message_reactions ORDER BY 1, 2, 3, 4, 5",
        columns = 7,
    )

    private fun winnerOf(
        author: AccountId = alice,
        type: DagPayloadType = DagPayloadType.REACTION,
        key: String = "up",
        on: MessageId = target,
    ): Pair<String, String>? = table()
        .map { it.split("|") }
        .firstOrNull { it[1] == MessageIdAdapter.encode(on) && it[2] == type.name && it[3] == key && it[4] == author.id }
        ?.let { it[5] to it[6] }

    private fun win(n: Int, op: MarkOp) = MessageIdAdapter.encode(id(n)) to op.name

    @Test
    fun insert_addRemoveAdd_convergesToAdd() = runTest {
        join()
        put(reaction(1, MarkOp.ADD))
        assertEquals(win(1, MarkOp.ADD), winnerOf())
        put(reaction(2, MarkOp.REMOVE, prev = listOf(1)))
        assertEquals(win(2, MarkOp.REMOVE), winnerOf())
        assertEquals(emptyList(), messages.marksOf(room, listOf(target)))
        put(reaction(3, MarkOp.ADD, prev = listOf(2)))

        assertEquals(win(3, MarkOp.ADD), winnerOf())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.REACTION, "up", alice)),
            messages.marksOf(room, listOf(target)),
        )
    }

    @Test
    fun insert_concurrentAddAndRemove_higherIdWinsInEitherArrivalOrder() = runTest {
        join()
        put(reaction(2, MarkOp.ADD))
        put(reaction(1, MarkOp.REMOVE))
        assertEquals(win(2, MarkOp.ADD), winnerOf())
        startOver()
        put(reaction(1, MarkOp.REMOVE))
        put(reaction(2, MarkOp.ADD))
        assertEquals(win(2, MarkOp.ADD), winnerOf())
    }

    @Test
    fun insert_lateAncestorWithHigherId_doesNotOverrideDescendant() = runTest {
        join()
        put(reaction(1, MarkOp.REMOVE, prev = listOf(9)))
        put(reaction(9, MarkOp.ADD))

        assertEquals(win(1, MarkOp.REMOVE), winnerOf())
    }

    @Test
    fun updateAncestryComplete_orphanWhoseAncestryCompletes_beatsOlderHigherIdNode() = runTest {
        join()
        put(reaction(5, MarkOp.ADD))
        put(reaction(1, MarkOp.REMOVE, prev = listOf(3)), complete = false)
        assertEquals(win(5, MarkOp.ADD), winnerOf())

        put(reaction(3, MarkOp.ADD, prev = listOf(5)))
        messages.updateAncestryComplete(id(1), true)

        assertEquals(win(1, MarkOp.REMOVE), winnerOf())
    }

    @Test
    fun updateVerificationState_rejectedNode_dropsOutOfTheGroup() = runTest {
        join()
        put(reaction(1, MarkOp.ADD))
        put(reaction(2, MarkOp.REMOVE, prev = listOf(1)), state = VerificationState.PENDING)
        assertEquals(win(2, MarkOp.REMOVE), winnerOf())

        messages.updateVerificationState(id(2), VerificationState.REJECTED)
        assertEquals(win(1, MarkOp.ADD), winnerOf())

        messages.updateVerificationState(id(1), VerificationState.REJECTED)
        assertEquals(null, winnerOf())
    }

    @Test
    fun updateAuthorization_invalidPinDropsOut_validPinIsReadable() = runTest {
        join()
        put(targetText())
        put(pin(1, MarkOp.ADD))
        assertEquals(win(1, MarkOp.ADD), winnerOf(type = DagPayloadType.PIN, key = ""))
        assertEquals(emptyList(), pinned(), "an unjudged pin does not count")

        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)
        assertEquals(listOf(target), pinned())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.PIN, "", alice)),
            messages.marksOf(room, listOf(target)),
        )

        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.INVALID)
        assertEquals(null, winnerOf(type = DagPayloadType.PIN, key = ""))
        assertEquals(emptyList(), pinned())
    }

    @Test
    fun updateAuthorization_invalidNewestPin_letsTheOlderPinWin() = runTest {
        join()
        put(targetText())
        put(pin(1, MarkOp.ADD))
        put(pin(2, MarkOp.REMOVE, prev = listOf(1)))
        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)
        assertEquals(emptyList(), pinned())

        messages.updateAuthorizationNow(listOf(id(2)), MessageAuthorization.INVALID)

        assertEquals(listOf(target), pinned())
    }

    @Test
    fun pinnedMessages_twoAdminsPinOneMessage_listItOnce() = runTest {
        join()
        put(targetText())
        put(pin(1, MarkOp.ADD))
        put(pin(2, MarkOp.ADD, sender = bob))
        messages.updateAuthorizationNow(listOf(id(1), id(2)), MessageAuthorization.VALID)

        assertEquals(listOf(target), pinned())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.PIN, "", bob)),
            messages.marksOf(room, listOf(target)),
            "one pin group per target, named for the winning node's author",
        )
    }

    @Test
    fun pinnedMessages_otherAdminUnpins_targetLeavesTheList() = runTest {
        join()
        put(targetText())
        put(pin(1, MarkOp.ADD))
        put(pin(2, MarkOp.REMOVE, prev = listOf(1), sender = bob))
        messages.updateAuthorizationNow(listOf(id(1), id(2)), MessageAuthorization.VALID)

        assertEquals(emptyList(), pinned())
        assertEquals(win(2, MarkOp.REMOVE), winnerOf(author = bob, type = DagPayloadType.PIN, key = ""))
        assertEquals(1, table().size, "the pin group keeps one row whoever wins")
    }

    @Test
    fun pinnedMessages_hiddenTarget_isNotListed() = runTest {
        join()
        put(targetText(), state = VerificationState.REJECTED)
        put(pin(1, MarkOp.ADD))
        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)

        assertEquals(emptyList(), pinned())
    }

    @Test
    fun marksOf_winnerFromNonMember_isHidden() = runTest {
        join()
        val stranger = AccountId("stranger-account")
        put(reaction(1, MarkOp.ADD, sender = stranger))
        put(reaction(2, MarkOp.ADD, sender = bob, key = "heart"))

        assertEquals(
            listOf(MessageMark(target, DagPayloadType.REACTION, "heart", bob)),
            messages.marksOf(room, listOf(target)),
        )
    }

    @Test
    fun marksOf_noTargets_isEmpty() = runTest {
        join()
        put(reaction(1, MarkOp.ADD))

        assertEquals(emptyList(), messages.marksOf(room, emptyList()))
        assertEquals(emptyList(), messages.marksOf(room, listOf(otherTarget)))
    }

    @Test
    fun marksOf_orderedByWinnerCreationTime() = runTest {
        join()
        put(reaction(3, MarkOp.ADD, key = "late"))
        put(reaction(1, MarkOp.ADD, key = "early"))

        assertEquals(listOf("early", "late"), messages.marksOf(room, listOf(target)).map { it.key })
    }

    @Test
    fun rebuildMarks_equalsTheIncrementalTable() = runTest {
        join()
        put(reaction(1, MarkOp.ADD))
        put(reaction(2, MarkOp.REMOVE, prev = listOf(1)))
        put(reaction(3, MarkOp.ADD, sender = bob, on = otherTarget, key = "heart"))
        put(pin(4, MarkOp.ADD))
        put(pin(5, MarkOp.ADD, sender = bob))
        messages.updateAuthorizationNow(listOf(id(4), id(5)), MessageAuthorization.VALID)
        val incremental = table()
        assertTrue(incremental.isNotEmpty())

        messages.rebuildMarks()

        assertEquals(incremental, table())
    }

    @Test
    fun rebuildMarks_staleTable_isCorrected() = runTest {
        join()
        put(reaction(1, MarkOp.ADD))
        val expected = table()
        world.execute("UPDATE message_reactions SET op = 'REMOVE'")
        world.execute("UPDATE messages SET mark_target = NULL WHERE payload_type = 'PIN'")

        messages.rebuildMarks()

        assertEquals(expected, table())
    }

    @Test
    fun insert_anyArrivalOrderOfOneDag_givesTheSameTable() = runTest {
        join()
        val dag = fuzzDag()
        dag.forEach { put(it) }
        val expected = table()
        assertTrue(expected.size > 3, "the fixture must exercise several groups")

        val random = Random(20260211)
        repeat(50) { round ->
            startOver()
            dag.shuffled(random).forEach { put(it) }
            assertEquals(expected, table(), "arrival order $round")
        }
    }

    /**
     * Sixteen reaction and pin nodes by two authors on two targets and two keys, each descending from a few earlier
     * ones; the pins are left unjudged, which still counts them in their group.
     */
    private fun fuzzDag(): List<DagPayload> {
        val random = Random(7)
        val ranks = (1..16).shuffled(random)
        return (0 until 16).map { i ->
            val prev = (0 until i).filter { random.nextInt(3) == 0 }.map { ranks[it] }
            if (i >= 12) return@map pin(
                n = ranks[i],
                op = if (random.nextBoolean()) MarkOp.ADD else MarkOp.REMOVE,
                prev = prev,
                sender = if (i % 2 == 0) bob else alice,
                on = if (i % 3 == 0) target else otherTarget,
            )
            reaction(
                n = ranks[i],
                op = if (random.nextBoolean()) MarkOp.ADD else MarkOp.REMOVE,
                prev = prev,
                sender = if (i % 3 == 0) bob else alice,
                on = if (i % 2 == 0) target else otherTarget,
                key = if (i % 4 < 2) "up" else "heart",
            )
        }
    }
}
