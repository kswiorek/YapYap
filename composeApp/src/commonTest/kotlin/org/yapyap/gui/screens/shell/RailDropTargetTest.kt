package org.yapyap.gui.screens.shell

import org.yapyap.gui.prefs.RailSlot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId

class RailDropTargetTest {
    private val ids = HashMap<String, SpaceId>()

    private fun id(name: String): SpaceId = ids.getOrPut(name) { SpaceId(RoomId(Uuid.random())) }

    private fun space(name: String, top: Float, container: String? = null) =
        RailItemBounds(RailRef.Space(id(name)), container, top, top + 48f)

    private fun folder(id: String, top: Float, bottom: Float, children: Int) =
        RailItemBounds(RailRef.Folder(id), null, top, bottom, children)

    /** Three spaces a, b, c of 48 high at 0, 56 and 112. */
    private val plain = listOf(space("a", 0f), space("b", 56f), space("c", 112f))

    /** a, then an open folder f (header 0..40 after a, spaces x and y), then c. */
    private val withOpenFolder = listOf(
        space("a", 0f),
        folder("f", 56f, 232f, 2),
        space("x", 104f, "f"),
        space("y", 160f, "f"),
        space("c", 240f),
    )

    @Test
    fun resolveRailDrop_middleOfAnotherSpace_stacksOnIt() {
        assertEquals(RailDrop.Stack(id("b")), resolveRailDrop(RailRef.Space(id("a")), 80f, plain))
    }

    @Test
    fun resolveRailDrop_upperEdgeOfASpace_insertsBeforeIt() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot(null, 1), lineY = 56f),
            resolveRailDrop(RailRef.Space(id("c")), 58f, plain),
        )
    }

    @Test
    fun resolveRailDrop_lowerEdgeOfASpace_insertsAfterIt() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot(null, 2), lineY = 104f),
            resolveRailDrop(RailRef.Space(id("a")), 102f, plain),
        )
    }

    @Test
    fun resolveRailDrop_gapBetweenSpaces_insertsOnTheNearerSide() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot(null, 1), lineY = 56f),
            resolveRailDrop(RailRef.Space(id("c")), 54f, plain),
        )
    }

    @Test
    fun resolveRailDrop_aboveTheFirst_insertsAtTheTop() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot(null, 0), lineY = 0f),
            resolveRailDrop(RailRef.Space(id("c")), -30f, plain),
        )
    }

    @Test
    fun resolveRailDrop_belowTheLast_insertsAtTheEnd() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot(null, 3), lineY = 160f),
            resolveRailDrop(RailRef.Space(id("a")), 400f, plain),
        )
    }

    @Test
    fun resolveRailDrop_overTheDraggedIcon_isNull() {
        assertNull(resolveRailDrop(RailRef.Space(id("b")), 80f, plain))
    }

    @Test
    fun resolveRailDrop_nothingInTheRail_isNull() {
        assertNull(resolveRailDrop(RailRef.Space(id("a")), 10f, emptyList()))
    }

    @Test
    fun resolveRailDrop_middleOfACollapsedFolder_joinsIt() {
        val items = listOf(space("a", 0f), folder("f", 56f, 104f, 3))

        assertEquals(RailDrop.IntoFolder("f", 3), resolveRailDrop(RailRef.Space(id("a")), 80f, items))
    }

    @Test
    fun resolveRailDrop_spaceInsideAnOpenFolder_insertsAmongItsSpaces() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot("f", 1), lineY = 160f),
            resolveRailDrop(RailRef.Space(id("a")), 162f, withOpenFolder),
        )
    }

    @Test
    fun resolveRailDrop_openFolderHeader_insertsAtItsStart() {
        assertEquals(
            RailDrop.SpaceSlot(RailSlot("f", 0), lineY = 104f),
            resolveRailDrop(RailRef.Space(id("a")), 70f, withOpenFolder),
        )
    }

    @Test
    fun resolveRailDrop_middleOfASpaceInAFolder_stacksOnIt() {
        assertEquals(RailDrop.Stack(id("y")), resolveRailDrop(RailRef.Space(id("a")), 184f, withOpenFolder))
    }

    @Test
    fun resolveRailDrop_folderDraggedOverASpace_movesBeforeOrAfterByHalf() {
        assertEquals(RailDrop.FolderSlot(1, lineY = 56f), resolveRailDrop(RailRef.Folder("g"), 70f, plain))
        assertEquals(RailDrop.FolderSlot(2, lineY = 104f), resolveRailDrop(RailRef.Folder("g"), 90f, plain))
    }

    @Test
    fun resolveRailDrop_folderDraggedOverAnOpenFolderSpace_countsTheWholeFolderAsOneEntry() {
        val items = withOpenFolder + folder("g", 300f, 348f, 2)

        assertEquals(RailDrop.FolderSlot(1, lineY = 56f), resolveRailDrop(RailRef.Folder("g"), 110f, items))
        assertEquals(RailDrop.FolderSlot(2, lineY = 232f), resolveRailDrop(RailRef.Folder("g"), 200f, items))
    }

    @Test
    fun resolveRailDrop_folderOverItself_isNull() {
        assertNull(resolveRailDrop(RailRef.Folder("f"), 100f, withOpenFolder))
    }
}
