package org.yapyap.orchestrator.fold.room

import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.protocol.envelopes.SettingEntry
import kotlin.random.Random
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * One room's history for the fold tests. Nodes are kept in the order they are emitted, which is the canonical order
 * unless a fold is given another one, and each is a second newer than the one before. A node builds on everything
 * emitted before it unless it names its parents, so concurrent nodes are those that name the same base.
 *
 * A parent may be a node made elsewhere, such as one the projector published. With [transitive] off, the parents a node
 * names are its whole ancestry: the stress worlds of the dynamics fuzzer.
 */
internal class RoomWorld(private val transitive: Boolean = true) {
    private val emitted = ArrayList<MessageId>()
    private val parentsById = HashMap<MessageId, List<MessageId>>()
    val order: List<MessageId> get() = emitted
    val nodes = HashMap<MessageId, RoomFoldNode>()
    val ancestors = HashMap<MessageId, Set<MessageId>>()

    /** The first node emitted: every world here begins with its genesis. */
    val genesisId: MessageId get() = emitted.first()

    /** Every node so far: the base for nodes that are to be concurrent. */
    fun frontier(): List<MessageId> = emitted.toList()

    fun parentsOf(id: MessageId): List<MessageId> = parentsById.getValue(id)

    /** A node by [author]; a null [event] is a content row, or a pin with [pin]. */
    fun emit(
        author: AccountId,
        event: RoomEventPayload?,
        parents: Collection<MessageId> = frontier(),
        pin: Boolean = false,
    ): MessageId {
        val id = MessageId(Uuid.random())
        emitted.add(id)
        parentsById[id] = parents.toList()
        nodes[id] = RoomFoldNode(id, author, Instant.fromEpochSeconds(emitted.size.toLong()), event, pin)
        ancestors[id] =
            if (transitive) parents.flatMapTo(HashSet()) { ancestors[it].orEmpty() + it } else parents.toHashSet()
        return id
    }

    /** A `RoomCreated` without parents. */
    fun genesis(
        author: AccountId,
        members: List<AccountId> = emptyList(),
        owner: AccountId? = null,
        roomType: RoomType = RoomType.TEXT_CHANNEL,
        settings: List<SettingEntry> = emptyList(),
        bans: List<AccountId> = emptyList(),
        spaceId: SpaceId? = null,
        name: String = "room",
    ): MessageId = emit(
        author,
        RoomEventPayload.RoomCreated(members, name, roomType, spaceId, owner = owner, settings = settings, bans = bans),
        emptyList(),
    )

    /**
     * The fold of [order] with the nodes [without] taken out of the history. The genesis is the first `RoomCreated`
     * or `SelfRoomCreated` without parents in that order, as the projector resolves it.
     */
    fun fold(
        defaultRoleId: RoleId? = null,
        order: List<MessageId> = this.order,
        without: Set<MessageId> = emptySet(),
        onOscillation: () -> Unit = {},
        onWalk: (walkIndex: Int, result: RoomReplayResult) -> Unit = { _, _ -> },
    ): RoomReplayResult {
        val kept = order.filter { it !in without }
        val genesis = kept.first {
            val event = nodes.getValue(it).event
            parentsOf(it).isEmpty() &&
                    (event is RoomEventPayload.RoomCreated || event is RoomEventPayload.SelfRoomCreated)
        }
        return roomFoldToFixpoint(
            order = kept,
            nodes = nodes.filterKeys { it !in without },
            ancestors = ancestors.filterKeys { it !in without }.mapValues { (_, closure) -> closure - without },
            genesis = RoomGenesisInfo(genesis),
            defaultRoleId = defaultRoleId,
            onOscillation = onOscillation,
            onWalk = onWalk,
        )
    }

    /**
     * The folds with the concurrent nodes [first] and [second], emitted one after the other, in both canonical orders,
     * each under a label for the failure message.
     */
    fun foldBothOrders(
        first: MessageId,
        second: MessageId,
        defaultRoleId: RoleId? = null,
    ): List<Pair<String, RoomReplayResult>> {
        val at = emitted.indexOf(first)
        check(emitted.indexOf(second) == at + 1) { "the two nodes were not emitted one after the other" }
        check(first !in ancestors.getValue(second)) { "the second node builds on the first: not concurrent" }
        val swapped = frontier().toMutableList().also {
            it[at] = second
            it[at + 1] = first
        }
        return listOf(
            "as emitted" to fold(defaultRoleId),
            "swapped" to fold(defaultRoleId, order = swapped),
        )
    }

    /** Another canonical order: a random linear extension of the ancestry. */
    fun randomTopologicalOrder(random: Random): List<MessageId> {
        val placed = LinkedHashSet<MessageId>()
        val remaining = emitted.toMutableList()
        while (remaining.isNotEmpty()) {
            val ready = remaining.filter { ancestors.getValue(it).all { ancestor -> ancestor in placed } }
            val next = ready.random(random)
            placed.add(next)
            remaining.remove(next)
        }
        return placed.toList()
    }
}
