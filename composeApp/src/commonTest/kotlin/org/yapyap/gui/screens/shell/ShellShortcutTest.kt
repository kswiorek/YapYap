package org.yapyap.gui.screens.shell

import androidx.compose.ui.input.key.Key
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class ShellShortcutTest {

    private fun room() = RoomId(Uuid.random())

    @Test
    fun shellShortcutFor_primaryLetters_mapToTheirActions() {
        assertEquals(ShellShortcut.QuickSwitcher, shellShortcutFor(Key.K, primary = true, alt = false, shift = false))
        assertEquals(ShellShortcut.NewRoom, shellShortcutFor(Key.N, primary = true, alt = false, shift = false))
        assertEquals(ShellShortcut.Settings, shellShortcutFor(Key.Comma, primary = true, alt = false, shift = false))
    }

    @Test
    fun shellShortcutFor_altArrows_stepThroughRooms() {
        assertEquals(
            ShellShortcut.PreviousRoom,
            shellShortcutFor(Key.DirectionUp, primary = false, alt = true, shift = false)
        )
        assertEquals(
            ShellShortcut.NextRoom,
            shellShortcutFor(Key.DirectionDown, primary = false, alt = true, shift = false)
        )
    }

    @Test
    fun shellShortcutFor_shiftEscape_marksAllRead() {
        assertEquals(
            ShellShortcut.MarkAllRead,
            shellShortcutFor(Key.Escape, primary = false, alt = false, shift = true)
        )
    }

    @Test
    fun shellShortcutFor_unmodifiedOrExtraModifiers_isNull() {
        assertNull(shellShortcutFor(Key.K, primary = false, alt = false, shift = false))
        assertNull(shellShortcutFor(Key.K, primary = true, alt = false, shift = true))
        assertNull(shellShortcutFor(Key.DirectionUp, primary = true, alt = true, shift = false))
        assertNull(shellShortcutFor(Key.Escape, primary = false, alt = false, shift = false))
    }

    @Test
    fun adjacentRoom_forwardAndBack_followListOrder() {
        val rooms = List(3) { room() }
        assertEquals(rooms[1], adjacentRoom(rooms, rooms[0], 1))
        assertEquals(rooms[0], adjacentRoom(rooms, rooms[1], -1))
    }

    @Test
    fun adjacentRoom_atTheEnds_staysPut() {
        val rooms = List(3) { room() }
        assertEquals(rooms[2], adjacentRoom(rooms, rooms[2], 1))
        assertEquals(rooms[0], adjacentRoom(rooms, rooms[0], -1))
    }

    @Test
    fun adjacentRoom_nothingSelected_picksAnEnd() {
        val rooms = List(3) { room() }
        assertEquals(rooms[0], adjacentRoom(rooms, null, 1))
        assertEquals(rooms[2], adjacentRoom(rooms, null, -1))
    }

    @Test
    fun adjacentRoom_noRooms_isNull() {
        assertNull(adjacentRoom(emptyList(), null, 1))
    }
}
