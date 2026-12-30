package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.gui.TestScene
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.files.FakeFileTransferService
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.redImages
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.prefs.MessageDisplay
import org.yapyap.gui.state.RoomAccess
import org.yapyap.gui.state.RoomFixtures
import org.yapyap.gui.state.memoryPrefs
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.MessageAttachment

@OptIn(ExperimentalComposeUiApi::class)
class MessageRowTest {
    private val alice = AccountId("alice")

    private fun context(display: MessageDisplay) = MessageContext(
        names = mapOf(alice to "Alice"),
        availability = emptyMap(),
        localId = null,
        roomNames = emptyMap(),
        timestamps24h = true,
        quoteOf = { error("Nothing is quoted") },
        access = RoomAccess(canWrite = true, canReact = true, canPin = true, archived = false),
        display = display,
    )

    /** The height of a one-line message's row before the pointer is on it, and while it is. */
    private fun TestScope.heights(showHeader: Boolean, display: MessageDisplay): Pair<Int, Int> {
        val message = RoomFixtures.text("hello", from = alice)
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
                    MessageRow(message, showHeader, context(display), MessageCallbacks({}, {}, {}, {}, {}))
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

    /** The labels on screen after a right-click at [at] on a message with a picture that is on this device. */
    private fun TestScope.menuAt(at: Offset): Set<String> {
        val picture = MessageAttachment(FileId("a".repeat(64)), "cat.png", "image/png", 1, MediaSize(80, 40))
        val message = RoomFixtures.text("hello", from = alice, attachments = listOf(picture))
        val service = FakeFileTransferService()
        service.states[picture.fileId] = FileState.Available(FileSource.LocalPath(Path("cat.png")))
        val files = FilesController(backgroundScope, service, onError = {}).also { it.start() }
        val prefs = memoryPrefs(backgroundScope)
        return TestScene(this, 600, 800) {
            CompositionLocalProvider(
                LocalFilesController provides files,
                LocalUiPreferences provides prefs,
                LocalOpenSheet provides {},
                LocalOpenLightbox provides {},
                LocalYapImageLoader provides redImages(),
            ) {
                MessageRow(message, true, context(MessageDisplay.entries.first()), MessageCallbacks({}, {}, {}, {}, {}))
            }
        }.use { scene ->
            scene.settle(20)
            scene.scene.sendPointerEvent(PointerEventType.Move, at)
            scene.scene.sendPointerEvent(
                PointerEventType.Press,
                at,
                buttons = PointerButtons(isSecondaryPressed = true),
                button = PointerButton.Secondary,
            )
            scene.settle(20)
            scene.scene.semanticsOwners.flatMap { texts(it.unmergedRootSemanticsNode) }.toSet()
        }
    }

    private fun texts(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + node.children.flatMap(::texts)

    @Test
    fun rightClick_onAPicture_offersToCopyIt() = runTest {
        assertContains(menuAt(Offset(90f, 80f)), "Copy image")
        assertFalse("Copy image" in menuAt(Offset(500f, 10f)), "Beside the picture the menu is the message's alone")
    }

    @Test
    fun hover_oneLineMessage_keepsTheRowsHeight() = runTest {
        for (display in MessageDisplay.entries) for (showHeader in listOf(true, false)) {
            val (resting, hovered) = heights(showHeader, display)
            assertEquals(resting, hovered, "$display, header $showHeader")
        }
    }
}
