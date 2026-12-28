package org.yapyap.gui.prefs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.protocol.SpaceRailEntry as AccountRailEntry

class SpaceRailTest {
    private fun space(key: String) = SpaceRailEntry.Space(key)

    private fun folder(id: String, vararg keys: String, expanded: Boolean = false) =
        SpaceRailEntry.Folder(id, keys.toList(), expanded)

    private fun rail(vararg entries: SpaceRailEntry) = SpaceRail(entries.toList())

    @Test
    fun reconcile_newSpaces_appendsThemInOrder() {
        val result = rail(space("a")).reconcile(listOf("b", "a", "c"))

        assertEquals(rail(space("a"), space("b"), space("c")), result)
    }

    @Test
    fun reconcile_goneSpaces_dropsThemAndDissolvesFolderOfOne() {
        val result = rail(space("a"), folder("f", "b", "c")).reconcile(listOf("a", "c"))

        assertEquals(rail(space("a"), space("c")), result)
    }

    @Test
    fun keys_withFolder_listsSpacesInDisplayOrder() {
        assertEquals(listOf("a", "b", "c", "d"), rail(space("a"), folder("f", "b", "c"), space("d")).keys)
    }

    @Test
    fun moveSpace_downwardAtTopLevel_landsBeforeTheSlot() {
        val result = rail(space("a"), space("b"), space("c")).moveSpace("a", RailSlot(null, 2))

        assertEquals(rail(space("b"), space("a"), space("c")), result)
    }

    @Test
    fun moveSpace_justBelowItself_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.moveSpace("a", RailSlot(null, 1)))
    }

    @Test
    fun moveSpace_upwardAtTopLevel_landsBeforeTheSlot() {
        val result = rail(space("a"), space("b"), space("c")).moveSpace("c", RailSlot(null, 0))

        assertEquals(rail(space("c"), space("a"), space("b")), result)
    }

    @Test
    fun moveSpace_intoFolder_insertsAtTheSlot() {
        val result = rail(space("a"), folder("f", "b", "c")).moveSpace("a", RailSlot("f", 1))

        assertEquals(rail(folder("f", "b", "a", "c")), result)
    }

    @Test
    fun moveSpace_outOfFolderOfTwo_dissolvesTheFolder() {
        val result = rail(space("a"), folder("f", "b", "c")).moveSpace("c", RailSlot(null, 0))

        assertEquals(rail(space("c"), space("a"), space("b")), result)
    }

    @Test
    fun moveSpace_withinFolder_reorders() {
        val result = rail(folder("f", "a", "b", "c")).moveSpace("a", RailSlot("f", 3))

        assertEquals(rail(folder("f", "b", "c", "a")), result)
    }

    @Test
    fun moveSpace_unknownFolder_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.moveSpace("a", RailSlot("missing", 0)))
    }

    @Test
    fun moveFolder_downward_landsBeforeTheSlot() {
        val result = rail(folder("f", "a", "b"), space("c"), space("d")).moveFolder("f", 2)

        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")), result)
    }

    @Test
    fun stack_twoLooseSpaces_formFolderWhereTheTargetStood() {
        val result = rail(space("a"), space("b"), space("c")).stack("a", "c", "f")

        assertEquals(rail(space("b"), folder("f", "c", "a")), result)
    }

    @Test
    fun stack_ontoSpaceInFolder_joinsThatFolderAtItsEnd() {
        val result = rail(space("a"), folder("f", "b", "c", expanded = true)).stack("a", "b", "new")

        assertEquals(rail(folder("f", "b", "c", "a", expanded = true)), result)
    }

    @Test
    fun stack_ontoItself_changesNothing() {
        val start = rail(space("a"), space("b"))

        assertEquals(start, start.stack("a", "a", "f"))
    }

    @Test
    fun styleFolder_nameAndColour_areStoredOnTheFolder() {
        val result = rail(space("a"), folder("f", "b", "c")).styleFolder("f", " Work ", "#3498DB")

        assertEquals(
            rail(space("a"), SpaceRailEntry.Folder("f", listOf("b", "c"), name = "Work", colour = "#3498DB")),
            result,
        )
    }

    @Test
    fun styleFolder_blankNameAndNullColour_clearThem() {
        val styled = SpaceRailEntry.Folder("f", listOf("a", "b"), name = "Work", colour = "#3498DB")

        assertEquals(rail(folder("f", "a", "b")), rail(styled).styleFolder("f", "  ", null))
    }

    @Test
    fun styleFolder_unknownFolder_leavesTheRail() {
        assertEquals(rail(folder("f", "a", "b")), rail(folder("f", "a", "b")).styleFolder("x", "Work", null))
    }

    @Test
    fun accountRail_thereAndBack_keepsAllButWhichFoldersAreOpen() {
        val (a, b, c) = List(3) { Uuid.random().toString() }
        val styled = SpaceRailEntry.Folder("f", listOf(b, c), expanded = true, name = "Work", colour = "#3498DB")
        val start = rail(space(a), styled)

        val saved = start.toAccountRail()

        assertEquals(rail(space(a), styled.copy(expanded = false)), SpaceRail.of(saved, openFolders = emptyList()))
        assertEquals(start, SpaceRail.of(saved, openFolders = start.openFolders))
    }

    @Test
    fun accountRail_longFolderName_isCut() {
        val named = SpaceRailEntry.Folder("f", List(2) { Uuid.random().toString() }, name = "é".repeat(300))

        val saved = rail(named).toAccountRail().single() as AccountRailEntry.Folder

        assertEquals("é".repeat(SpaceRail.MAX_FOLDER_NAME_CHARS), saved.name)
    }

    @Test
    fun containerOf_spaceInFolder_returnsFolderId() {
        val start = rail(space("a"), folder("f", "b", "c"))

        assertEquals("f", start.containerOf("c"))
        assertEquals(null, start.containerOf("a"))
    }

    @Test
    fun decode_savedRail_roundTrips() {
        val prefs = UiPreferences(spaceRail = rail(space("a"), folder("f", "b", "c", expanded = true)))

        assertEquals(prefs, UiPreferences.decode(prefs.encode()))
    }

    @Test
    fun moveSpaceUp_movesBeforeThePreviousSibling() {
        assertEquals(rail(space("b"), space("a"), space("c")), rail(space("a"), space("b"), space("c")).moveSpaceUp("b"))
    }

    @Test
    fun moveSpaceDown_movesAfterTheNextSiblingAndStopsAtTheEnd() {
        val start = rail(space("a"), space("b"), space("c"))
        assertEquals(rail(space("a"), space("c"), space("b")), start.moveSpaceDown("b"))
        assertEquals(start, start.moveSpaceDown("c"))
        assertEquals(start, start.moveSpaceUp("a"))
    }

    @Test
    fun moveSpaceUpAndDown_withinFolder_staysInTheFolder() {
        val start = rail(folder("f", "a", "b", "c"))
        assertEquals(rail(folder("f", "b", "a", "c")), start.moveSpaceDown("a"))
        assertEquals(rail(folder("f", "a", "c", "b")), start.moveSpaceUp("c"))
    }

    @Test
    fun moveFolderUpAndDown_reordersTopLevelEntries() {
        val start = rail(folder("f", "a", "b"), space("c"), space("d"))
        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")), start.moveFolderDown("f"))
        assertEquals(rail(space("c"), folder("f", "a", "b"), space("d")).moveFolderUp("f"), start)
    }
}
