package org.yapyap.gui.prefs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.SpaceRailEntry

class OldSpaceRailTest {
    private val spaces = List(3) { SpaceId(RoomId(Uuid.random())) }
    private val keys = spaces.map { it.roomId.value.toString() }

    @Test
    fun decode_preferencesOfAnOlderVersion_giveTheRailAndItsOpenFolders() {
        val old = UiPreferences.decode(
            """{"spaceRail":{"entries":[{"type":"space","key":"${keys[0]}"},{"type":"folder","id":"f",""" +
                    """"spaces":["${keys[1]}","${keys[2]}"],"expanded":true,"name":"Work","colour":"#3498DB"}]}}""",
        ).spaceRail

        assertEquals(
            listOf(SpaceRailEntry.Space(spaces[0]), SpaceRailEntry.Folder("f", spaces.drop(1), "Work", "#3498DB")),
            old.toEntries(),
        )
        assertEquals(listOf("f"), old.openFolders)
    }

    @Test
    fun toEntries_longFolderNameAndUnreadableSpace_areCutAndLeftOut() {
        val old = OldSpaceRail(
            listOf(OldSpaceRail.Entry.Space("no space"), OldSpaceRail.Entry.Folder("f", keys, name = "é".repeat(300))),
        )

        val folder = SpaceRailEntry.Folder("f", spaces, "é".repeat(SpaceRail.MAX_FOLDER_NAME_CHARS), null)
        assertEquals(listOf<SpaceRailEntry>(folder), old.toEntries())
    }
}
