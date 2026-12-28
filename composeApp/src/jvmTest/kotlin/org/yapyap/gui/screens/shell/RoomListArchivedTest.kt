package org.yapyap.gui.screens.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.state.RoomFixtures
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.RoomListView
import org.yapyap.gui.state.memoryPrefs
import org.yapyap.protocol.RoomId

/** The archived rooms at the end of the Main list: drawn for real and clicked. */
@OptIn(ExperimentalComposeUiApi::class)
class RoomListArchivedTest {
    private val room = RoomFixtures.item(RoomFixtures.room("Weekend"))
    private val archived = RoomFixtures.item(RoomFixtures.room("Old plans"), hidden = true, unread = true)

    private class Shown(val scene: TestScene, val selected: List<RoomId>) {
        fun picture(): List<Byte> = assertNotNull(scene.render().encodeToData()).bytes.toList()

        fun click(y: Float) {
            val at = Offset(60f, y)
            scene.scene.sendPointerEvent(PointerEventType.Press, at)
            scene.scene.sendPointerEvent(PointerEventType.Release, at)
            scene.settle()
        }
    }

    private fun TestScope.shown(archived: List<RoomListItem>, test: (Shown) -> Unit) {
        var open by mutableStateOf(false)
        val prefs = memoryPrefs(backgroundScope)
        val selected = mutableListOf<RoomId>()
        TestScene(this, 280, 320) {
            CompositionLocalProvider(LocalUiPreferences provides prefs, LocalOpenSheet provides {}) {
                RoomList(
                    view = RoomListView.MAIN,
                    onView = {},
                    entries = emptyList(),
                    items = listOf(room),
                    archived = archived,
                    archivedOpen = open,
                    onToggleArchived = { open = !open },
                    selectedId = null,
                    localId = RoomFixtures.me,
                    availability = emptyMap(),
                    onSelect = { selected += it },
                    actions = RoomListActions({ _, _ -> }, { _, _ -> }, {}, {}, {}),
                    onNewRoom = {},
                    onFind = {},
                )
            }
        }.use { scene ->
            scene.settle()
            test(Shown(scene, selected))
        }
    }

    @Test
    fun archived_headerClicked_showsTheRoomsUntilClickedAgain() = runTest {
        shown(listOf(archived)) { list ->
            val folded = list.picture()
            list.click(ROOM_UNDER_HEADER_Y)
            assertEquals(emptyList(), list.selected)

            list.click(HEADER_Y)
            assertNotEquals(folded, list.picture())
            list.click(ROOM_UNDER_HEADER_Y)
            assertEquals(listOf(archived.details.roomId), list.selected)

            list.click(HEADER_Y)
            list.click(ROOM_UNDER_HEADER_Y)
            assertEquals(1, list.selected.size)
        }
    }

    @Test
    fun archived_none_hasNoHeader() = runTest {
        var without = emptyList<Byte>()
        shown(emptyList()) { list ->
            without = list.picture()
            list.click(HEADER_Y)
            assertEquals(without, list.picture())
        }
        shown(listOf(archived)) { assertNotEquals(without, it.picture()) }
    }

    private companion object {
        const val HEADER_Y = 144f
        const val ROOM_UNDER_HEADER_Y = 175f
    }
}
