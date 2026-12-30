package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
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
import org.yapyap.gui.state.RoomFixtures
import org.yapyap.protocol.ShownStatus

/** The status in the user panel: drawn for real, and chosen from its menu. */
@OptIn(ExperimentalComposeUiApi::class)
class UserPanelTest {
    private class Shown(val scene: TestScene, val chosen: List<ShownStatus>) {
        fun picture(): List<Byte> = assertNotNull(scene.render().encodeToData()).bytes.toList()

        fun click(at: Offset) {
            scene.scene.sendPointerEvent(PointerEventType.Move, at)
            scene.scene.sendPointerEvent(PointerEventType.Press, at)
            scene.scene.sendPointerEvent(PointerEventType.Release, at)
            scene.settle()
        }
    }

    private fun TestScope.shown(status: ShownStatus, chosen: ShownStatus?, test: (Shown) -> Unit) {
        val picked = mutableListOf<ShownStatus>()
        val local = RoomFixtures.account(RoomFixtures.me, "Ania").copy(availability = status)
        TestScene(this, WIDTH, HEIGHT) {
            CompositionLocalProvider(LocalOpenSheet provides {}) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
                    UserPanel(local, onSettings = {}, onEditProfile = {}, chosen = chosen, onChoose = { picked += it })
                }
            }
        }.use { scene ->
            scene.settle()
            test(Shown(scene, picked))
        }
    }

    @Test
    fun eachStatus_looksDifferent() = runTest {
        val pictures = mutableListOf<List<Byte>>()
        ShownStatus.entries.forEach { status -> shown(status, ShownStatus.ONLINE) { pictures += it.picture() } }
        assertEquals(ShownStatus.entries.size, pictures.distinct().size)
    }

    @Test
    fun statusClicked_opensTheMenu_andAPickIsPassedOn() = runTest {
        shown(ShownStatus.ONLINE, ShownStatus.ONLINE) { panel ->
            val closed = panel.picture()
            panel.click(PERSON)
            assertNotEquals(closed, panel.picture())
            panel.click(MIDDLE_ITEM)
            assertEquals(listOf(ShownStatus.AWAY), panel.chosen)
        }
    }

    @Test
    fun noStatusToChoose_opensNoMenu() = runTest {
        shown(ShownStatus.OFFLINE, chosen = null) { panel ->
            val before = panel.picture()
            panel.click(PERSON)
            assertEquals(before, panel.picture())
        }
    }

    private companion object {
        const val WIDTH = 280
        const val HEIGHT = 240
        val PERSON = Offset(60f, 212f)
        val MIDDLE_ITEM = Offset(80f, 135f)
    }
}
