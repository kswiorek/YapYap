package org.yapyap.orchestrator.fold.room

import org.yapyap.orchestrator.store.RelationState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val FuzzAlice = AccountId("dm-fuzz-alice")
private val FuzzBob = AccountId("dm-fuzz-bob")
private val FuzzPair = listOf(FuzzAlice, FuzzBob)
private val EVERY_VALUE = RelationValue.entries.toList()

private fun otherOf(account: AccountId): AccountId = if (account == FuzzAlice) FuzzBob else FuzzAlice

/**
 * A random DM: a genesis per account (the second one only sometimes), then noise by two devices of each account. A
 * device builds on its own last node and on a random part of what the others wrote, so events are concurrent in every
 * shape. Emission order is the canonical order; [ancestors] are true closures.
 */
private class DirectFuzzWorld(private val r: Random) {
    val order = ArrayList<MessageId>()
    val nodes = HashMap<MessageId, RoomFoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()
    val genesis: RoomGenesisInfo
    private val roots = ArrayList<MessageId>()

    init {
        val created = RoomEventPayload.RoomCreated(FuzzPair.sortedBy { it.id }, "", RoomType.DIRECT, null)
        genesis = RoomGenesisInfo(emit(FuzzAlice, created, emptyList()))
        roots += genesis.nodeId
        if (r.nextBoolean()) roots += emit(FuzzBob, created, emptyList())
    }

    /**
     * [count] events by four devices (two per account): relation events drawn from [values] of their author, or
     * content rows when it gives none.
     */
    fun noise(count: Int, values: (AccountId) -> List<RelationValue>) {
        val devices = listOf(FuzzAlice, FuzzAlice, FuzzBob, FuzzBob)
        val heads = devices.indices.associateWith { roots[r.nextInt(roots.size)] }.toMutableMap()
        repeat(count) {
            val device = r.nextInt(devices.size)
            val author = devices[device]
            val allowed = values(author)
            val event = if (allowed.isEmpty()) null else RoomEventPayload.RelationSet(allowed[r.nextInt(allowed.size)])
            heads[device] = emit(author, event, (randomParents() + heads.getValue(device)).distinct())
        }
    }

    /** A random part of everything emitted so far, never empty. */
    fun randomParents(): List<MessageId> =
        order.filter { r.nextInt(3) == 0 }.ifEmpty { listOf(order[r.nextInt(order.size)]) }

    fun relation(author: AccountId, value: RelationValue, parents: List<MessageId>): MessageId =
        emit(author, RoomEventPayload.RelationSet(value), parents)

    private fun emit(author: AccountId, event: RoomEventPayload?, parents: List<MessageId>): MessageId {
        val id = MessageId(Uuid.random())
        order.add(id)
        nodes[id] = RoomFoldNode(id, author, Instant.fromEpochSeconds(order.size.toLong()), event, pin = false)
        ancestors[id] = parents.flatMapTo(HashSet()) { ancestors.getValue(it) + it }
        return id
    }

    /** The fixpoint over the world [without] nodes no other node descends from. */
    fun fold(without: Set<MessageId> = emptySet()): RoomReplayResult =
        roomFoldToFixpoint(order.filter { it !in without }, nodes, ancestors, genesis)
}

/**
 * Dynamics fuzzer for the DM fold (docs/modules/friends/friends.md §4.2, §4.6), the sibling of [RoomFoldDynamicsFuzzTest]:
 * the invariants of any world, and planted events whose outcome the concurrency rule decides, asserted on every seed.
 * Like the room fold, the DM fold is a function of the canonical order; each planted concurrent pair is emitted in a
 * random order, so the seeds cover both sides of the tie-break.
 */
class DirectRoomFoldFuzzTest {

    @Test
    fun fold_randomRelationEvents_keepPairInvariants() {
        val seeds = 5000
        var blockedSeeds = 0
        var friendSeeds = 0
        repeat(seeds) { seed ->
            val r = Random(seed)
            val world = DirectFuzzWorld(r)
            world.noise(4 + r.nextInt(12)) { EVERY_VALUE }
            val output = world.fold().output
            val relation = checkNotNull(output.relation) { "seed $seed: a DM folds without a relation" }

            assertEquals(FuzzPair.toSet(), output.members.keys, "seed $seed: the pair is the whole room")
            for (member in output.members.values) {
                if (member.status == RoomMemberStatus.ACTIVE) continue
                assertEquals(RoomMemberStatus.REMOVED, member.status, "seed $seed")
                val removal = checkNotNull(member.removalNodeId) { "seed $seed: removed without a boundary" }
                val block = world.nodes.getValue(removal)
                assertEquals(RoomEventPayload.RelationSet(RelationValue.BLOCKED), block.event, "seed $seed")
                assertTrue(block.authorAccountId != member.accountId, "seed $seed: removed by its own block")
            }
            val active = output.members.values.all { it.status == RoomMemberStatus.ACTIVE }
            if (relation.state == RelationState.FRIENDS || relation.state == RelationState.REQUESTED) {
                assertTrue(active, "seed $seed: ${relation.state} while a block is on")
            }
            assertEquals(output, world.fold().output, "seed $seed: fold not deterministic")
            if (!active) blockedSeeds++
            if (relation.state == RelationState.FRIENDS) friendSeeds++
        }
        println("dm-fuzz invariants: $seeds seeds, blocked=$blockedSeeds friends=$friendSeeds")
        assertTrue(blockedSeeds > 0, "expected seeds that end with a block on")
        assertTrue(friendSeeds > 0, "expected seeds that end as friends")
    }

    /**
     * A none, a decline or a block by X, concurrent with a `FRIEND` by either account: the `FRIEND` is void, so the
     * world folds as if it were absent. Y never blocks, so X is never `REMOVED` and its narrowing always applies; when
     * the narrowing is a none, X never blocks either, so the none is never an unblock.
     */
    @Test
    fun fold_narrowingConcurrentWithFriend_voidsTheFriend() {
        val seeds = 5000
        val narrowings = listOf(RelationValue.NONE, RelationValue.DECLINED, RelationValue.BLOCKED)
        var friendMattered = 0
        repeat(seeds) { seed ->
            val r = Random(seed)
            val narrower = FuzzPair[r.nextInt(2)]
            val narrowing = narrowings[r.nextInt(narrowings.size)]
            val world = DirectFuzzWorld(r)
            world.noise(2 + r.nextInt(10)) { author ->
                if (author == narrower && narrowing != RelationValue.NONE) EVERY_VALUE else EVERY_VALUE - RelationValue.BLOCKED
            }
            val friendAuthor = FuzzPair[r.nextInt(2)]
            val narrowingParents = world.randomParents()
            val friendParents = world.randomParents()
            val friend: MessageId
            val narrowingId: MessageId
            if (r.nextBoolean()) {
                narrowingId = world.relation(narrower, narrowing, narrowingParents)
                friend = world.relation(friendAuthor, RelationValue.FRIEND, friendParents)
            } else {
                friend = world.relation(friendAuthor, RelationValue.FRIEND, friendParents)
                narrowingId = world.relation(narrower, narrowing, narrowingParents)
            }

            assertEquals(
                world.fold(without = setOf(friend)).output,
                world.fold().output,
                "seed $seed: $narrowing by $narrower did not void the concurrent FRIEND by $friendAuthor",
            )
            // How often the FRIEND would have changed the state without the narrowing: the assertion is not vacuous.
            val withoutNarrowing = world.fold(without = setOf(narrowingId)).output
            if (world.fold(without = setOf(narrowingId, friend)).output != withoutNarrowing) friendMattered++
        }
        println("dm-fuzz narrowing: $seeds seeds, friendMattered=$friendMattered")
        assertTrue(friendMattered > seeds / 10, "expected seeds where the FRIEND alone changes the state")
    }

    /** A block by X with an unblock and a repeated block concurrent after it: Y ends `REMOVED`, the relation none. */
    @Test
    fun fold_unblockConcurrentWithRepeatedBlock_staysBlocked() {
        val seeds = 5000
        repeat(seeds) { seed ->
            val r = Random(seed)
            val blocker = FuzzPair[r.nextInt(2)]
            val world = DirectFuzzWorld(r)
            world.noise(r.nextInt(10)) { EVERY_VALUE }
            val block = world.relation(blocker, RelationValue.BLOCKED, world.randomParents())
            val unblockParents = (world.randomParents() + block).distinct()
            val againParents = (world.randomParents() + block).distinct()
            if (r.nextBoolean()) {
                world.relation(blocker, RelationValue.NONE, unblockParents)
                world.relation(blocker, RelationValue.BLOCKED, againParents)
            } else {
                world.relation(blocker, RelationValue.BLOCKED, againParents)
                world.relation(blocker, RelationValue.NONE, unblockParents)
            }

            val output = world.fold().output
            assertEquals(
                RoomMemberStatus.REMOVED,
                output.members.getValue(otherOf(blocker)).status,
                "seed $seed: the unblock beat a concurrent block",
            )
            assertEquals(RelationState.NONE, output.relation?.state, "seed $seed")
        }
    }

    /** Concurrent first requests from both accounts amid content rows end as friends, both `ACTIVE`. */
    @Test
    fun fold_concurrentFirstRequests_endAsFriends() {
        val seeds = 2000
        repeat(seeds) { seed ->
            val r = Random(seed)
            val world = DirectFuzzWorld(r)
            world.noise(r.nextInt(10)) { emptyList() }
            val first = FuzzPair[r.nextInt(2)]
            val parents = mapOf(FuzzAlice to world.randomParents(), FuzzBob to world.randomParents())
            for (account in listOf(first, otherOf(first))) {
                world.relation(account, RelationValue.FRIEND, parents.getValue(account))
            }

            val output = world.fold().output
            assertEquals(RelationState.FRIENDS, output.relation?.state, "seed $seed")
            assertTrue(output.members.values.all { it.status == RoomMemberStatus.ACTIVE }, "seed $seed")
        }
    }
}

