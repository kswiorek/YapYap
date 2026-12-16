package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.MessageAuthorization
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.MessageMark
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DagPayloadType
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.testfixtures.epochSeconds
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** The reaction / pin winner table against real SQLite: one winner per group, whatever the arrival order. */
class MessageReactionsJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val room = RoomId(Uuid.random())
    private val alice = FixtureAccountId
    private val bob = AccountId("bob-account")
    private val target = id(900)
    private val otherTarget = id(901)

    private fun id(n: Int) = MessageId(Uuid.parse("00000000-0000-4000-8000-${n.toString().padStart(12, '0')}"))

    private fun reaction(
        n: Int,
        op: MarkOp,
        prev: List<Int> = emptyList(),
        sender: AccountId = alice,
        on: MessageId = target,
        key: String = "up",
    ) = DagPayload.Reaction(
        messageId = id(n),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = prev.map { id(it) },
        createdAt = epochSeconds(n.toLong()),
        target = on,
        key = key,
        op = op,
    )

    private fun pin(
        n: Int,
        op: MarkOp,
        prev: List<Int> = emptyList(),
        sender: AccountId = alice,
        on: MessageId = target,
    ) = DagPayload.Pin(
        messageId = id(n),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = prev.map { id(it) },
        createdAt = epochSeconds(n.toLong()),
        target = on,
        op = op,
    )

    private suspend fun openRepository(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, alice, FixtureDevicePeerId)
        DefaultIdentityStore(db, DeviceType.DESKTOP).upsertChainAccount(
            bob, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "bob",
        )
        val rooms = DefaultRoomRepository(db)
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "marks")
        rooms.upsertMember(room, alice, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, alice)
        rooms.upsertMember(room, bob, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        seedAccess(db, room, bob)
        return DefaultMessageRepository(db)
    }

    /** The text message [target] itself, so the pinned list has a renderable message to show. */
    private fun targetText() = DagPayload.Text(
        messageId = target,
        roomId = room,
        senderAccountId = bob,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(0),
        text = "pin me",
    )

    private suspend fun DefaultMessageRepository.pinned(): List<MessageId> =
        pinnedMessages(room).map { it.payload.messageId }

    private suspend fun DefaultMessageRepository.put(
        node: DagPayload,
        state: VerificationState = VerificationState.VERIFIED,
        complete: Boolean = true,
    ) {
        insert(node, isOrphaned = false, ancestryComplete = complete, verificationState = state)
    }

    /** Every `message_reactions` row as text, sorted: the table's whole content. */
    private fun table(): List<String> = connection!!.driver.executeQuery(
        identifier = null,
        sql = "SELECT room_id, target_id, payload_type, mark_key, author_account_id, winner_node_id, op " +
                "FROM message_reactions ORDER BY 1, 2, 3, 4, 5",
        mapper = { cursor ->
            val rows = mutableListOf<String>()
            while (cursor.next().value) rows += (0..6).joinToString("|") { cursor.getString(it).orEmpty() }
            QueryResult.Value(rows)
        },
        parameters = 0,
        binders = null,
    ).value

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
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.ADD))
        assertEquals(win(1, MarkOp.ADD), winnerOf())
        messages.put(reaction(2, MarkOp.REMOVE, prev = listOf(1)))
        assertEquals(win(2, MarkOp.REMOVE), winnerOf())
        assertEquals(emptyList(), messages.marksOf(room, listOf(target)))
        messages.put(reaction(3, MarkOp.ADD, prev = listOf(2)))

        assertEquals(win(3, MarkOp.ADD), winnerOf())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.REACTION, "up", alice)),
            messages.marksOf(room, listOf(target)),
        )
    }

    @Test
    fun insert_concurrentAddAndRemove_higherIdWinsInEitherArrivalOrder() = runTest {
        val messages = openRepository()
        messages.put(reaction(2, MarkOp.ADD))
        messages.put(reaction(1, MarkOp.REMOVE))
        assertEquals(win(2, MarkOp.ADD), winnerOf())
        closeDb()

        val swapped = openRepository()
        swapped.put(reaction(1, MarkOp.REMOVE))
        swapped.put(reaction(2, MarkOp.ADD))
        assertEquals(win(2, MarkOp.ADD), winnerOf())
    }

    @Test
    fun insert_lateAncestorWithHigherId_doesNotOverrideDescendant() = runTest {
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.REMOVE, prev = listOf(9)))
        messages.put(reaction(9, MarkOp.ADD))

        assertEquals(win(1, MarkOp.REMOVE), winnerOf())
    }

    @Test
    fun updateAncestryComplete_orphanWhoseAncestryCompletes_beatsOlderHigherIdNode() = runTest {
        val messages = openRepository()
        messages.put(reaction(5, MarkOp.ADD))
        messages.put(reaction(1, MarkOp.REMOVE, prev = listOf(3)), complete = false)
        assertEquals(win(5, MarkOp.ADD), winnerOf())

        messages.put(reaction(3, MarkOp.ADD, prev = listOf(5)))
        messages.updateAncestryComplete(id(1), true)

        assertEquals(win(1, MarkOp.REMOVE), winnerOf())
    }

    @Test
    fun updateVerificationState_rejectedNode_dropsOutOfTheGroup() = runTest {
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.ADD))
        messages.put(reaction(2, MarkOp.REMOVE, prev = listOf(1)), state = VerificationState.PENDING)
        assertEquals(win(2, MarkOp.REMOVE), winnerOf())

        messages.updateVerificationState(id(2), VerificationState.REJECTED)
        assertEquals(win(1, MarkOp.ADD), winnerOf())

        messages.updateVerificationState(id(1), VerificationState.REJECTED)
        assertEquals(null, winnerOf())
    }

    @Test
    fun updateAuthorization_invalidPinDropsOut_validPinIsReadable() = runTest {
        val messages = openRepository()
        messages.put(targetText())
        messages.put(pin(1, MarkOp.ADD))
        assertEquals(win(1, MarkOp.ADD), winnerOf(type = DagPayloadType.PIN, key = ""))
        assertEquals(emptyList(), messages.pinned(), "an unjudged pin does not count")

        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)
        assertEquals(listOf(target), messages.pinned())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.PIN, "", alice)),
            messages.marksOf(room, listOf(target)),
        )

        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.INVALID)
        assertEquals(null, winnerOf(type = DagPayloadType.PIN, key = ""))
        assertEquals(emptyList(), messages.pinned())
    }

    @Test
    fun updateAuthorization_invalidNewestPin_letsTheOlderPinWin() = runTest {
        val messages = openRepository()
        messages.put(targetText())
        messages.put(pin(1, MarkOp.ADD))
        messages.put(pin(2, MarkOp.REMOVE, prev = listOf(1)))
        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)
        assertEquals(emptyList(), messages.pinned())

        messages.updateAuthorizationNow(listOf(id(2)), MessageAuthorization.INVALID)

        assertEquals(listOf(target), messages.pinned())
    }

    @Test
    fun pinnedMessages_twoAdminsPinOneMessage_listItOnce() = runTest {
        val messages = openRepository()
        messages.put(targetText())
        messages.put(pin(1, MarkOp.ADD))
        messages.put(pin(2, MarkOp.ADD, sender = bob))
        messages.updateAuthorizationNow(listOf(id(1), id(2)), MessageAuthorization.VALID)

        assertEquals(listOf(target), messages.pinned())
        assertEquals(
            listOf(MessageMark(target, DagPayloadType.PIN, "", bob)),
            messages.marksOf(room, listOf(target)),
            "one pin group per target, named for the winning node's author",
        )
    }

    @Test
    fun pinnedMessages_otherAdminUnpins_targetLeavesTheList() = runTest {
        val messages = openRepository()
        messages.put(targetText())
        messages.put(pin(1, MarkOp.ADD))
        messages.put(pin(2, MarkOp.REMOVE, prev = listOf(1), sender = bob))
        messages.updateAuthorizationNow(listOf(id(1), id(2)), MessageAuthorization.VALID)

        assertEquals(emptyList(), messages.pinned())
        assertEquals(win(2, MarkOp.REMOVE), winnerOf(author = bob, type = DagPayloadType.PIN, key = ""))
        assertEquals(1, table().size, "the pin group keeps one row whoever wins")
    }

    @Test
    fun pinnedMessages_hiddenTarget_isNotListed() = runTest {
        val messages = openRepository()
        messages.put(targetText(), state = VerificationState.REJECTED)
        messages.put(pin(1, MarkOp.ADD))
        messages.updateAuthorizationNow(listOf(id(1)), MessageAuthorization.VALID)

        assertEquals(emptyList(), messages.pinned())
    }

    @Test
    fun marksOf_winnerFromNonMember_isHidden() = runTest {
        val messages = openRepository()
        val stranger = AccountId("stranger-account")
        messages.put(reaction(1, MarkOp.ADD, sender = stranger))
        messages.put(reaction(2, MarkOp.ADD, sender = bob, key = "heart"))

        assertEquals(
            listOf(MessageMark(target, DagPayloadType.REACTION, "heart", bob)),
            messages.marksOf(room, listOf(target)),
        )
    }

    @Test
    fun marksOf_noTargets_isEmpty() = runTest {
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.ADD))

        assertEquals(emptyList(), messages.marksOf(room, emptyList()))
        assertEquals(emptyList(), messages.marksOf(room, listOf(otherTarget)))
    }

    @Test
    fun marksOf_orderedByWinnerCreationTime() = runTest {
        val messages = openRepository()
        messages.put(reaction(3, MarkOp.ADD, key = "late"))
        messages.put(reaction(1, MarkOp.ADD, key = "early"))

        assertEquals(listOf("early", "late"), messages.marksOf(room, listOf(target)).map { it.key })
    }

    @Test
    fun rebuildMarks_equalsTheIncrementalTable() = runTest {
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.ADD))
        messages.put(reaction(2, MarkOp.REMOVE, prev = listOf(1)))
        messages.put(reaction(3, MarkOp.ADD, sender = bob, on = otherTarget, key = "heart"))
        messages.put(pin(4, MarkOp.ADD))
        messages.put(pin(5, MarkOp.ADD, sender = bob))
        messages.updateAuthorizationNow(listOf(id(4), id(5)), MessageAuthorization.VALID)
        val incremental = table()
        assertTrue(incremental.isNotEmpty())

        messages.rebuildMarks()

        assertEquals(incremental, table())
    }

    @Test
    fun rebuildMarks_staleTable_isCorrected() = runTest {
        val messages = openRepository()
        messages.put(reaction(1, MarkOp.ADD))
        val expected = table()
        connection!!.driver.execute(null, "UPDATE message_reactions SET op = 'REMOVE'", 0)
        connection!!.driver.execute(null, "UPDATE messages SET mark_target = NULL WHERE payload_type = 'PIN'", 0)

        messages.rebuildMarks()

        assertEquals(expected, table())
    }

    @Test
    fun insert_anyArrivalOrderOfOneDag_givesTheSameTable() = runTest {
        val dag = fuzzDag()
        openRepository().let { messages -> dag.forEach { messages.put(it) } }
        val expected = table()
        assertTrue(expected.size > 3, "the fixture must exercise several groups")
        closeDb()

        val random = Random(20260211)
        repeat(50) { round ->
            val messages = openRepository()
            dag.shuffled(random).forEach { messages.put(it) }
            assertEquals(expected, table(), "arrival order $round")
            closeDb()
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
