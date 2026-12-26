package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.files.FilesController
import org.yapyap.gui.files.LocalFilesController
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.prefs.MessageDisplay
import org.yapyap.gui.prefs.UiPreferencesController
import org.yapyap.gui.state.RoomAccess
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.file.StoredFile
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId
import org.yapyap.protocol.MessageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Instant
import kotlin.uuid.Uuid

class MessageRowTest {
    private object NoFiles : FileTransferService {
        override val fileChanges: Flow<FileId> = emptyFlow()
        override suspend fun fileState(fileId: FileId): FileState = FileState.NotDownloaded
        override suspend fun storedFiles(): List<StoredFile> = emptyList()
        override suspend fun downloadFile(fileId: FileId) = Unit
        override suspend fun cancelDownload(fileId: FileId) = Unit
        override suspend fun deleteFile(fileId: FileId) = Unit
    }

    /** The height of a one-line message's row before the pointer is on it, and while it is. */
    @OptIn(ExperimentalComposeUiApi::class)
    private suspend fun heights(showHeader: Boolean, display: MessageDisplay): Pair<Int, Int> =
        withContext(Dispatchers.Main) {
            val alice = AccountId("alice")
            val message = MessageDisplayItem.Text(
                MessageId(Uuid.random()),
                alice,
                Instant.fromEpochMilliseconds(0),
                "hello",
                emptyList(),
            )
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
            val scope = CoroutineScope(Dispatchers.Main)
            val files = FilesController(scope, NoFiles, onError = {})
            val prefs = UiPreferencesController(scope, { null }, { }, { })
            var height = -1
            val scene = ImageComposeScene(600, 200, Density(1f), coroutineContext = Dispatchers.Main) {
                CompositionLocalProvider(
                    LocalFilesController provides files,
                    LocalUiPreferences provides prefs,
                    LocalOpenSheet provides {},
                ) {
                    Box(Modifier.onSizeChanged { height = it.height }) {
                        MessageRow(message, showHeader, context, MessageCallbacks({}, {}, {}, {}, {}))
                    }
                }
            }
            val start = System.nanoTime()
            suspend fun settle() = repeat(5) {
                scene.render(System.nanoTime() - start)
                delay(20)
            }
            try {
                settle()
                val resting = height
                val before = scene.render(System.nanoTime() - start).encodeToData()!!.bytes
                scene.sendPointerEvent(PointerEventType.Move, Offset(200f, 10f))
                settle()
                val after = scene.render(System.nanoTime() - start).encodeToData()!!.bytes
                assertNotEquals(before.toList(), after.toList(), "The pointer did not reach the row")
                resting to height
            } finally {
                scene.close()
                scope.cancel()
            }
        }

    @Test
    fun hover_oneLineMessage_keepsTheRowsHeight() = runBlocking {
        for (display in MessageDisplay.entries) for (showHeader in listOf(true, false)) {
            val (resting, hovered) = heights(showHeader, display)
            assertEquals(resting, hovered, "$display, header $showHeader")
        }
    }
}
