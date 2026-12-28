package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.files.FakeFileTransferService
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.prefs.MessageDisplay
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomFixtures
import org.yapyap.gui.state.memoryPrefs
import org.yapyap.protocol.AccountId

class MessageRowTest {
    /** The height of a one-line message's row before the pointer is on it, and while it is. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun TestScope.heights(showHeader: Boolean, display: MessageDisplay): Pair<Int, Int> {
        val alice = AccountId("alice")
        val message = RoomFixtures.text("hello", from = alice)
        val context = MessageContext(
            names = mapOf(alice to "Alice"),
            availability = emptyMap(),
            localId = null,
            roomNames = emptyMap(),
            timestamps24h = true,
            quoteOf = { error("Nothing is quoted") },
            access = RoomAccess(canWrite = true, canReact = true, canPin = true, archived = false),
            display = display,
        )
        val files = FilesController(backgroundScope, FakeFileTransferService(), onError = {})
        val prefs = memoryPrefs(backgroundScope)
        var height = -1
        return TestScene(this, 600, 200) {
            CompositionLocalProvider(
                LocalFilesController provides files,
                LocalUiPreferences provides prefs,
                LocalOpenSheet provides {},
            ) {
                Box(Modifier.onSizeChanged { height = it.height }) {
                    MessageRow(message, showHeader, context, MessageCallbacks({}, {}, {}, {}, {}))
                }
            }
        }.use { scene ->
            fun picture() = assertNotNull(scene.render().encodeToData()).bytes.toList()
            scene.settle()
            val resting = height
            val before = picture()
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(200f, 10f))
            scene.settle()
            assertNotEquals(before, picture(), "The pointer did not reach the row")
            resting to height
        }
    }

    @Test
    fun hover_oneLineMessage_keepsTheRowsHeight() = runTest {
        for (display in MessageDisplay.entries) for (showHeader in listOf(true, false)) {
            val (resting, hovered) = heights(showHeader, display)
            assertEquals(resting, hovered, "$display, header $showHeader")
        }
    }
}
