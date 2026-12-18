package org.yapyap.gui.state

import org.yapyap.protocol.RoomId

/** One row of the space pane's tree: a category header or a room. [key] identifies it in the list and in a drag. */
sealed interface SpaceTreeRow {
    val key: String

    data class Header(val category: String) : SpaceTreeRow {
        override val key: String get() = "category:$category"
    }

    data class Room(val item: RoomListItem) : SpaceTreeRow {
        override val key: String get() = "space-room:${roomKey(item.details.roomId)}"
    }
}

/** Where a room sits in the tree: in [category] (null: uncategorised), right after [after] (null: first of the category). */
data class RoomSlot(val category: String?, val after: RoomId?)

/** The Move up / Move down destinations of the room at a row index: null when it cannot move that way. */
data class RoomMoveTargets(val up: RoomSlot?, val down: RoomSlot?)

/** The metadata fields to write per room: a null value removes the key. */
typealias RoomMetadataWrites = Map<RoomId, Map<String, String?>>

/**
 * The rooms of a space as its pane shows them, read from the room metadata the control room carries: `category` (a name;
 * blank or missing: uncategorised, listed above every category) and `order` (one [FractionalOrder] key across the whole
 * space). Rooms sort by a valid key; rooms without one come after the keyed ones, in the core's space order, which
 * also breaks ties. The uncategorised rooms form the first section, then each category in the order of its first room;
 * a category's rooms keep their relative order. Archived rooms (the effective archive of the room) leave the tree and are
 * listed apart, unless the space itself is archived, which would otherwise archive every room of it.
 *
 * The write functions answer with the metadata to publish; they write an `order` key only to the rooms that must
 * change, like [FractionalOrder.reorder].
 */
class SpaceRoomTree private constructor(
    /** The sections of the live rooms: the uncategorised one first when it has rooms. */
    val sections: List<Section>,
    /** The archived rooms in tree order. */
    val archived: List<RoomListItem>,
    private val keys: Map<RoomId, String?>,
    private val categories: Map<RoomId, String?>,
) {
    class Section(val category: String?, val rooms: List<RoomListItem>)

    /** The names of the categories, in pane order. */
    val categoryNames: List<String> get() = sections.mapNotNull { it.category }

    /** The category of [roomId], null for none or an unknown room. */
    fun categoryOf(roomId: RoomId): String? = categories[roomId]

    private val order: List<RoomId> get() = sections.flatMap { section -> section.rooms.map { it.details.roomId } }

    /** The live rooms in pane order; hidden ones only when [includeHidden]. */
    fun visibleRooms(includeHidden: Boolean): List<RoomListItem> =
        sections.flatMap { it.rooms }.filter { includeHidden || !it.hidden }

    /** The archived rooms in tree order; hidden ones only when [includeHidden]. */
    fun archivedRooms(includeHidden: Boolean): List<RoomListItem> = archived.filter { includeHidden || !it.hidden }

    /**
     * The tree as rows: each category's header (a category left with no shown room has none) followed by its rooms,
     * unless it is in [folded]. Hidden rooms only when [includeHidden].
     */
    fun rows(folded: Set<String>, includeHidden: Boolean): List<SpaceTreeRow> = sections.flatMap { section ->
        val shown = section.rooms.filter { includeHidden || !it.hidden }
        val header = section.category?.takeIf { shown.isNotEmpty() }?.let { SpaceTreeRow.Header(it) }
        val rooms = if (section.category in folded) emptyList() else shown.map { SpaceTreeRow.Room(it) }
        listOfNotNull(header) + rooms
    }

    /** Where [roomId] sits in [rows] (a drag's draft of the tree): under the nearest header above it, after the room above. */
    fun slotOf(rows: List<SpaceTreeRow>, roomId: RoomId): RoomSlot {
        val index = rows.indexOfFirst { it is SpaceTreeRow.Room && it.item.details.roomId == roomId }
        require(index >= 0) { "Room not in the rows: $roomId" }
        val above = rows.subList(0, index)
        val header = above.filterIsInstance<SpaceTreeRow.Header>().lastOrNull()
        val previous = above.lastOrNull() as? SpaceTreeRow.Room
        return RoomSlot(header?.category, previous?.item?.details?.roomId)
    }

    /** The writes that put [roomId] in [slot]; none when it already is there. */
    fun place(roomId: RoomId, slot: RoomSlot): RoomMetadataWrites {
        val others = order.filter { it != roomId }
        val at = when {
            slot.after != null -> others.indexOf(slot.after) + 1
            else -> others.indexOfFirst { categories[it] == slot.category }.takeIf { it >= 0 }
                ?: if (slot.category == null) 0 else others.size
        }
        val target = others.toMutableList().apply { add(at, roomId) }
        val categoryChanged = categories[roomId] != slot.category
        if (!categoryChanged && target == order) return emptyMap()
        val writes = LinkedHashMap<RoomId, MutableMap<String, String?>>()
        FractionalOrder.reorder(keys, target).forEach { (id, key) ->
            writes.getOrPut(id) { LinkedHashMap() }[SpaceMetadataKeys.ORDER] = key
        }
        if (categoryChanged) writes.getOrPut(roomId) { LinkedHashMap() }[SpaceMetadataKeys.CATEGORY] = slot.category
        return writes
    }

    /**
     * Where the room at [index] of [rows] moves one place up or down: only among the rooms of its own category, so a
     * category's first room has no Move up and its last none down. Hidden, folded and archived rooms follow [rows].
     */
    fun moveTargets(rows: List<SpaceTreeRow>, index: Int): RoomMoveTargets {
        val row = rows.getOrNull(index) as? SpaceTreeRow.Room ?: return RoomMoveTargets(null, null)
        val category = categories[row.item.details.roomId]
        val previous = rows.getOrNull(index - 1) as? SpaceTreeRow.Room
        val beforePrevious = rows.getOrNull(index - 2) as? SpaceTreeRow.Room
        val next = rows.getOrNull(index + 1) as? SpaceTreeRow.Room
        return RoomMoveTargets(
            up = previous?.let { RoomSlot(category, beforePrevious?.item?.details?.roomId) },
            down = next?.let { RoomSlot(category, next.item.details.roomId) },
        )
    }

    /** The writes that move [roomId] to the end of [category] (null: uncategorised; a name no room has makes a new category). */
    fun moveToCategory(roomId: RoomId, category: String?): RoomMetadataWrites =
        place(roomId, RoomSlot(category, order.lastOrNull { it != roomId && categories[it] == category }))

    /** The writes that give every room of the category [from], archived ones too, the name [to]; blank removes the category. */
    fun rename(from: String, to: String): RoomMetadataWrites {
        val name = normalised(to)
        if (name == from) return emptyMap()
        return categories.filterValues { it == from }.mapValues { mapOf(SpaceMetadataKeys.CATEGORY to name) }
    }

    companion object {
        /** The category name as written: trimmed, null when blank. */
        fun normalised(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }

        fun of(space: SpaceListItem): SpaceRoomTree {
            val metadata = space.details.rooms.associate { it.roomId to it.metadata }
            val keys = space.rooms.associate { item ->
                val id = item.details.roomId
                id to metadata[id]?.get(SpaceMetadataKeys.ORDER)?.takeIf { FractionalOrder.isValid(it) }
            }
            val categories = space.rooms.associate { item ->
                val id = item.details.roomId
                id to normalised(metadata[id]?.get(SpaceMetadataKeys.CATEGORY))
            }
            val position = space.rooms.withIndex().associate { it.value.details.roomId to it.index }
            val sorted = space.rooms.sortedWith(
                compareBy<RoomListItem> { keys.getValue(it.details.roomId) == null }
                    .thenBy { keys.getValue(it.details.roomId).orEmpty() }
                    .thenBy { position.getValue(it.details.roomId) },
            )
            val (archived, live) = sorted.partition { it.details.archived && !space.details.archived }
            val byCategory = live.groupBy { categories.getValue(it.details.roomId) }
            val sections = (listOf<String?>(null) + live.mapNotNull { categories.getValue(it.details.roomId) })
                .distinct()
                .mapNotNull { category -> byCategory[category]?.let { Section(category, it) } }
            return SpaceRoomTree(sections, archived, keys, categories)
        }
    }
}
