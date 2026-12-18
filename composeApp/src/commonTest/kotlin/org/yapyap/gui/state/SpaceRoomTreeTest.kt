package org.yapyap.gui.state

import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.orchestrator.runtime.space.SpaceRoomView
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class SpaceRoomTreeTest {
    private val spaceId = SpaceId(RoomId(Uuid.random()))

    private class Spec(
        val id: RoomId = RoomId(Uuid.random()),
        val category: String? = null,
        val order: String? = null,
        val archived: Boolean = false,
        val hidden: Boolean = false,
    )

    private fun item(spec: Spec) = RoomListItem(
        details = RoomDetails(
            spec.id,
            "r",
            RoomType.TEXT_CHANNEL,
            spaceId,
            archived = spec.archived,
            members = emptyList(),
            accessBits = setOf(AccessBit.READ),
            hasNewerContent = false,
            directAccount = null,
            ownContent = false,
            othersContent = false,
            ownStart = false,
        ),
        preview = null,
        pinned = false,
        muted = false,
        hidden = spec.hidden,
        unread = false,
        mentionDot = false,
        title = "r",
        placement = RoomPlacement.MAIN,
    )

    private fun space(vararg specs: Spec, archived: Boolean = false) = SpaceListItem(
        SpaceDetails(
            spaceId,
            "Club",
            archived,
            JoinPolicy.OPEN,
            RoomMemberRole.ADMIN,
            RoleId(Uuid.random()),
            emptyList(),
            emptyMap(),
            emptyMap(),
            emptyList(),
            specs.map { spec ->
                SpaceRoomView(
                    spec.id,
                    buildMap {
                        spec.category?.let { put(SpaceMetadataKeys.CATEGORY, it) }
                        spec.order?.let { put(SpaceMetadataKeys.ORDER, it) }
                    },
                )
            },
        ),
        specs.map { item(it) },
    )

    private fun ids(rooms: List<RoomListItem>) = rooms.map { it.details.roomId }

    @Test
    fun of_roomsWithoutMetadata_formOneUncategorisedSectionInSpaceOrder() {
        val a = Spec()
        val b = Spec()

        val tree = SpaceRoomTree.of(space(a, b))

        assertEquals(1, tree.sections.size)
        assertNull(tree.sections.single().category)
        assertEquals(listOf(a.id, b.id), ids(tree.sections.single().rooms))
    }

    @Test
    fun of_uncategorisedAndBlankCategories_comeFirst() {
        val named = Spec(category = "Fun", order = "1")
        val blank = Spec(category = "  ", order = "2")
        val none = Spec(order = "3")

        val tree = SpaceRoomTree.of(space(named, blank, none))

        assertEquals(listOf(null, "Fun"), tree.sections.map { it.category })
        assertEquals(listOf(blank.id, none.id), ids(tree.sections.first().rooms))
    }

    @Test
    fun of_categories_followTheOrderOfTheirFirstRoom() {
        val b1 = Spec(category = "B", order = "1")
        val a1 = Spec(category = "A", order = "2")
        val b2 = Spec(category = "B", order = "3")

        val tree = SpaceRoomTree.of(space(a1, b2, b1))

        assertEquals(listOf("B", "A"), tree.categoryNames)
        assertEquals(listOf(b1.id, b2.id), ids(tree.sections.first().rooms))
    }

    @Test
    fun of_roomsWithoutAnOrder_followTheKeyedOnesInSpaceOrder() {
        val loose1 = Spec()
        val keyed = Spec(order = "5")
        val loose2 = Spec(order = "10")

        val tree = SpaceRoomTree.of(space(loose1, keyed, loose2))

        assertEquals(listOf(keyed.id, loose1.id, loose2.id), ids(tree.visibleRooms(includeHidden = true)))
    }

    @Test
    fun of_equalKeys_fallBackToSpaceOrder() {
        val first = Spec(order = "5")
        val second = Spec(order = "5")

        assertEquals(
            listOf(first.id, second.id),
            ids(SpaceRoomTree.of(space(first, second)).visibleRooms(includeHidden = true)),
        )
    }

    @Test
    fun of_archivedRooms_leaveTheTreeAndAreListedApart() {
        val live = Spec(category = "A")
        val old = Spec(category = "A", archived = true)

        val tree = SpaceRoomTree.of(space(old, live))

        assertEquals(listOf(live.id), ids(tree.visibleRooms(includeHidden = true)))
        assertEquals(listOf(old.id), ids(tree.archived))
    }

    @Test
    fun of_archivedSpace_keepsItsRoomsInTheTree() {
        val a = Spec(archived = true)
        val b = Spec(archived = true)

        val tree = SpaceRoomTree.of(space(a, b, archived = true))

        assertEquals(listOf(a.id, b.id), ids(tree.visibleRooms(includeHidden = true)))
        assertTrue(tree.archived.isEmpty())
    }

    @Test
    fun rows_foldedCategory_keepsItsHeaderOnly() {
        val a = Spec(category = "A")
        val u = Spec()

        val rows = SpaceRoomTree.of(space(a, u)).rows(folded = setOf("A"), includeHidden = true)

        assertEquals(listOf("space-room:${roomKey(u.id)}", "category:A"), rows.map { it.key })
    }

    @Test
    fun rows_categoryOfOnlyHiddenRooms_hasNoHeaderUntilRevealed() {
        val hidden = Spec(category = "A", hidden = true)
        val shown = Spec()
        val tree = SpaceRoomTree.of(space(hidden, shown))

        assertEquals(1, tree.rows(emptySet(), includeHidden = false).size)
        assertEquals(3, tree.rows(emptySet(), includeHidden = true).size)
    }

    @Test
    fun slotOf_roomUnderAHeader_isAfterTheRoomAboveInThatCategory() {
        val u = Spec()
        val a1 = Spec(category = "A")
        val a2 = Spec(category = "A")
        val tree = SpaceRoomTree.of(space(u, a1, a2))
        val rows = tree.rows(emptySet(), includeHidden = true)

        assertEquals(RoomSlot(null, null), tree.slotOf(rows, u.id))
        assertEquals(RoomSlot("A", null), tree.slotOf(rows, a1.id))
        assertEquals(RoomSlot("A", a1.id), tree.slotOf(rows, a2.id))
    }

    @Test
    fun place_sameSlot_writesNothing() {
        val a = Spec()
        val b = Spec(category = "A")
        val tree = SpaceRoomTree.of(space(a, b))

        assertTrue(tree.place(b.id, RoomSlot("A", null)).isEmpty())
    }

    @Test
    fun place_withinACategory_writesOneKeyAndNoCategory() {
        val a1 = Spec(category = "A", order = "2")
        val a2 = Spec(category = "A", order = "4")
        val a3 = Spec(category = "A", order = "6")
        val tree = SpaceRoomTree.of(space(a1, a2, a3))

        val writes = tree.place(a3.id, RoomSlot("A", null))

        assertEquals(setOf(a3.id), writes.keys)
        assertEquals(setOf(SpaceMetadataKeys.ORDER), writes.getValue(a3.id).keys)
        assertTrue(writes.getValue(a3.id).getValue(SpaceMetadataKeys.ORDER)!! < "2")
    }

    @Test
    fun place_intoAnotherCategory_writesTheCategoryAndTheKeyBetweenItsNeighbours() {
        val u = Spec(order = "2")
        val a1 = Spec(category = "A", order = "4")
        val a2 = Spec(category = "A", order = "8")
        val tree = SpaceRoomTree.of(space(u, a1, a2))

        val writes = tree.place(u.id, RoomSlot("A", a1.id))

        assertEquals(setOf(u.id), writes.keys)
        val fields = writes.getValue(u.id)
        assertEquals("A", fields[SpaceMetadataKeys.CATEGORY])
        val key = fields.getValue(SpaceMetadataKeys.ORDER)!!
        assertTrue("4" < key && key < "8")
    }

    @Test
    fun place_outOfItsCategory_removesTheCategoryKey() {
        val u = Spec(order = "2")
        val a1 = Spec(category = "A", order = "4")
        val tree = SpaceRoomTree.of(space(u, a1))

        val writes = tree.place(a1.id, RoomSlot(null, u.id))

        assertEquals(setOf(a1.id), writes.keys)
        assertEquals(mapOf<String, String?>(SpaceMetadataKeys.CATEGORY to null), writes.getValue(a1.id))
    }

    @Test
    fun place_roomsWithoutKeys_getKeysInTheNewOrder() {
        val a = Spec()
        val b = Spec()
        val c = Spec()
        val tree = SpaceRoomTree.of(space(a, b, c))

        val writes = tree.place(c.id, RoomSlot(null, null))

        assertEquals(setOf(a.id, b.id, c.id), writes.keys)
        val keys = listOf(c, a, b).map { writes.getValue(it.id).getValue(SpaceMetadataKeys.ORDER)!! }
        assertEquals(keys.sorted(), keys)
    }

    @Test
    fun moveToCategory_existingCategory_goesToItsEnd() {
        val u = Spec(order = "2")
        val a1 = Spec(category = "A", order = "4")
        val a2 = Spec(category = "A", order = "8")
        val tree = SpaceRoomTree.of(space(u, a1, a2))

        val writes = tree.moveToCategory(u.id, "A")

        assertEquals(setOf(u.id), writes.keys)
        assertEquals("A", writes.getValue(u.id)[SpaceMetadataKeys.CATEGORY])
        assertTrue(writes.getValue(u.id).getValue(SpaceMetadataKeys.ORDER)!! > "8")
    }

    @Test
    fun moveToCategory_newCategory_goesToTheEndOfTheTree() {
        val a = Spec(order = "2")
        val b = Spec(order = "4")
        val tree = SpaceRoomTree.of(space(a, b))

        val writes = tree.moveToCategory(a.id, "Fresh")

        assertEquals("Fresh", writes.getValue(a.id)[SpaceMetadataKeys.CATEGORY])
        assertTrue(writes.getValue(a.id).getValue(SpaceMetadataKeys.ORDER)!! > "4")
    }

    @Test
    fun moveToCategory_none_onlyRemovesTheCategoryWhenTheOrderAlreadyFits() {
        val u1 = Spec(order = "2")
        val u2 = Spec(order = "4")
        val a1 = Spec(category = "A", order = "6")
        val tree = SpaceRoomTree.of(space(u1, u2, a1))

        val writes = tree.moveToCategory(a1.id, null)

        assertEquals(mapOf<String, String?>(SpaceMetadataKeys.CATEGORY to null), writes[a1.id])
        assertEquals(setOf(a1.id), writes.keys)
    }

    @Test
    fun rename_category_rewritesEveryRoomOfIt_archivedOnesToo() {
        val a1 = Spec(category = "A")
        val a2 = Spec(category = "A", archived = true)
        val b = Spec(category = "B")
        val tree = SpaceRoomTree.of(space(a1, a2, b))

        val writes = tree.rename("A", " Games ")

        assertEquals(mapOf(a1.id to mapOf("category" to "Games"), a2.id to mapOf("category" to "Games")), writes)
    }

    @Test
    fun rename_toBlank_removesTheCategory() {
        val a1 = Spec(category = "A")

        val writes = SpaceRoomTree.of(space(a1)).rename("A", "  ")

        assertEquals(mapOf(a1.id to mapOf<String, String?>("category" to null)), writes)
    }

    @Test
    fun rename_toTheSameName_writesNothing() {
        val a1 = Spec(category = "A")

        assertTrue(SpaceRoomTree.of(space(a1)).rename("A", "A ").isEmpty())
    }

    @Test
    fun moveTargets_categoryFirstAndLast_onlyMoveWithinTheCategory() {
        val u = Spec()
        val a1 = Spec(category = "A")
        val a2 = Spec(category = "A")
        val b1 = Spec(category = "B")
        val tree = SpaceRoomTree.of(space(u, a1, a2, b1))
        val rows = tree.rows(folded = emptySet(), includeHidden = false)

        fun targets(room: Spec) = tree.moveTargets(rows, rows.indexOfFirst { it is SpaceTreeRow.Room && it.item.details.roomId == room.id })

        assertEquals(RoomMoveTargets(null, null), targets(u))
        assertEquals(RoomMoveTargets(null, RoomSlot("A", a2.id)), targets(a1))
        assertEquals(RoomMoveTargets(RoomSlot("A", null), null), targets(a2))
        assertEquals(RoomMoveTargets(null, null), targets(b1))
    }

    @Test
    fun moveTargets_skipsHiddenAndFoldedOrArchivedRooms() {
        val a1 = Spec(category = "A")
        val hidden = Spec(category = "A", hidden = true)
        val a2 = Spec(category = "A")
        val archived = Spec(category = "A", archived = true)
        val tree = SpaceRoomTree.of(space(a1, hidden, a2, archived))
        val visible = tree.rows(folded = emptySet(), includeHidden = false)
        val revealed = tree.rows(folded = emptySet(), includeHidden = true)
        val folded = tree.rows(folded = setOf("A"), includeHidden = false)

        val a2Visible = visible.indexOfFirst { it is SpaceTreeRow.Room && it.item.details.roomId == a2.id }
        assertEquals(RoomMoveTargets(RoomSlot("A", null), null), tree.moveTargets(visible, a2Visible))
        val a2Revealed = revealed.indexOfFirst { it is SpaceTreeRow.Room && it.item.details.roomId == a2.id }
        assertEquals(RoomMoveTargets(RoomSlot("A", a1.id), null), tree.moveTargets(revealed, a2Revealed))
        assertEquals(RoomMoveTargets(null, null), tree.moveTargets(folded, 0))
        assertEquals(RoomMoveTargets(null, null), tree.moveTargets(visible, visible.size))
    }
}
