package org.yapyap.gui.prefs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry

class SpaceRailTest {
    private val ids = HashMap<String, SpaceId>()

    private fun id(name: String): SpaceId = ids.getOrPut(name) { SpaceId(RoomId(Uuid.random())) }

    private fun ids(vararg names: String): List<SpaceId> = names.map(::id)

    private fun space(name: String) = SpaceRailEntry.Space(id(name))

    private fun folder(id: String, vararg spaces: String, name: String? = null, colour: String? = null) =
        SpaceRailEntry.Folder(id, ids(*spaces), name, colour)

    private fun rail(vararg entries: SpaceRailEntry) = SpaceRail(entries.toList())

    @Test
    fun reconcile_newSpaces_appendsThemInOrder() {
        val result = rail(space("a")).reconcile(ids("b", "a", "c"))

        assertEquals(rail(space("a"), space("b"), space("c")), result)
    }

    @Test
    fun reconcile_goneSpaces_dropsThemAndDissolvesFolderOfOne() {
        val result = rail(space("a"), folder("f", "b", "c")).reconcile(ids("a", "c"))

        assertEquals(rail(space("a"), space("c")), result)
    }

    @Test
    fun spaces_withFolder_listsSpacesInDisplayOrder() {
        assertEquals(ids("a", "b", "c", "d"), rail(space("a"), folder("f", "b", "c"), space("d")).spaces)
    }

    @Test
    fun moveSpace_downwardAtTopLevel_landsBeforeTheSlot() {
        val result = rail(space("a"), space("b"), space("c")).moveSpace(id("a"), RailSlot(null, 2))

        assertEquals(rail(space("b"), space("a"), space("c")), result)
    }

    @Test
    fun moveSpace_justBelowItself_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.moveSpace(id("a"), RailSlot(null, 1)))
    }

    @Test
    fun moveSpace_upwardAtTopLevel_landsBeforeTheSlot() {
        val result = rail(space("a"), space("b"), space("c")).moveSpace(id("c"), RailSlot(null, 0))

        assertEquals(rail(space("c"), space("a"), space("b")), result)
    }

    @Test
    fun moveSpace_intoFolder_insertsAtTheSlot() {
        val result = rail(space("a"), folder("f", "b", "c")).moveSpace(id("a"), RailSlot("f", 1))

        assertEquals(rail(folder("f", "b", "a", "c")), result)
    }

    @Test
    fun moveSpace_outOfFolderOfTwo_dissolvesTheFolder() {
        val result = rail(space("a"), folder("f", "b", "c")).moveSpace(id("c"), RailSlot(null, 0))

        assertEquals(rail(space("c"), space("a"), space("b")), result)
    }

    @Test
    fun moveSpace_withinFolder_reorders() {
        val result = rail(folder("f", "a", "b", "c")).moveSpace(id("a"), RailSlot("f", 3))

        assertEquals(rail(folder("f", "b", "c", "a")), result)
    }

    @Test
    fun moveSpace_unknownFolder_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.moveSpace(id("a"), RailSlot("missing", 0)))
    }

    @Test
    fun moveFolder_downward_landsBeforeTheSlot() {
        val result = rail(folder("f", "a", "b"), space("c"), space("d")).moveFolder("f", 2)

        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")), result)
    }

    @Test
    fun stack_twoLooseSpaces_formFolderWhereTheTargetStood() {
        val result = rail(space("a"), space("b"), space("c")).stack(id("a"), id("c"), "f")

        assertEquals(rail(space("b"), folder("f", "c", "a")), result)
    }

    @Test
    fun stack_ontoSpaceInFolder_joinsThatFolderAtItsEnd() {
        val result = rail(space("a"), folder("f", "b", "c")).stack(id("a"), id("b"), "new")

        assertEquals(rail(folder("f", "b", "c", "a")), result)
    }

    @Test
    fun stack_ontoItself_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.stack(id("a"), id("a"), "f"))
    }

    @Test
    fun styleFolder_nameAndColour_areStoredOnTheFolder() {
        val result = rail(space("a"), folder("f", "b", "c")).styleFolder("f", " Work ", "#3498DB")

        assertEquals(
            rail(space("a"), folder("f", "b", "c", name = "Work", colour = "#3498DB")),
            result,
        )
    }

    @Test
    fun styleFolder_blankNameAndNullColour_clearThem() {
        val styled = folder("f", "a", "b", name = "Work", colour = "#3498DB")

        assertEquals(rail(folder("f", "a", "b")), rail(styled).styleFolder("f", "  ", null))
    }

    @Test
    fun styleFolder_unknownFolder_leavesTheRail() {
        assertEquals(rail(folder("f", "a", "b")), rail(folder("f", "a", "b")).styleFolder("x", "Work", null))
    }

    @Test
    fun styleFolder_longName_isCut() {
        val named = rail(folder("f", "a", "b")).styleFolder("f", "é".repeat(300), null).entries.single()

        assertEquals("é".repeat(SpaceRail.MAX_FOLDER_NAME_CHARS), (named as SpaceRailEntry.Folder).name)
    }

    @Test
    fun containerOf_spaceInFolder_returnsFolderId() {
        val start = rail(space("a"), folder("f", "b", "c"))

        assertEquals("f", start.containerOf(id("c")))
        assertEquals(null, start.containerOf(id("a")))
    }

    @Test
    fun moveSpaceUp_movesBeforeThePreviousSibling() {
        assertEquals(rail(space("b"), space("a"), space("c")), rail(space("a"), space("b"), space("c")).moveSpaceUp(id("b")))
    }

    @Test
    fun moveSpaceDown_movesAfterTheNextSiblingAndStopsAtTheEnd() {
        val start = rail(space("a"), space("b"), space("c"))
        assertEquals(rail(space("a"), space("c"), space("b")), start.moveSpaceDown(id("b")))
        assertEquals(start, start.moveSpaceDown(id("c")))
        assertEquals(start, start.moveSpaceUp(id("a")))
    }

    @Test
    fun moveSpaceUpAndDown_withinFolder_staysInTheFolder() {
        val start = rail(folder("f", "a", "b", "c"))
        assertEquals(rail(folder("f", "b", "a", "c")), start.moveSpaceDown(id("a")))
        assertEquals(rail(folder("f", "a", "c", "b")), start.moveSpaceUp(id("c")))
    }

    @Test
    fun moveFolderUpAndDown_reordersTopLevelEntries() {
        val start = rail(folder("f", "a", "b"), space("c"), space("d"))
        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")), start.moveFolderDown("f"))
        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")).moveFolderUp("f"), start)
    }
}
