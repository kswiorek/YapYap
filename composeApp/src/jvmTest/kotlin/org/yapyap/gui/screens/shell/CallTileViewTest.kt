package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.gui.components.LocalOpenSheet
import org.yapyap.gui.state.CallTile
import org.yapyap.gui.state.CallTileContent
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.protocol.AccountId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

@OptIn(ExperimentalComposeUiApi::class)
class CallTileViewTest {
    private val anna = AccountId("anna")
    private val done = mutableListOf<String>()

    /** A small tile of Anna, 300 by 170, with a click in its upper right corner. */
    private fun clickCorner(content: CallTileContent) = runTest {
        val stop = { done += "stop watching" }.takeIf { content == CallTileContent.Screen }
        TestScene(this, 300, 170) {
            CompositionLocalProvider(LocalOpenSheet provides {}) {
                CallTileView(
                    tile = CallTile(
                        CallParticipant(
                            anna, Instant.fromEpochSeconds(1), muted = false, deafened = false,
                            camera = true, streaming = true, watchers = emptyMap(),
                        ),
                        content,
                        unwatched = false,
                    ),
                    people = CallPeople(mapOf(anna to "Anna"), null, emptySet(), emptyMap(), emptyMap(), 2.0, {}, { _, _ -> }, { _, _ -> }),
                    video = null,
                    show = { _, _ -> null },
                    mirrored = false,
                    speaking = false,
                    connection = null,
                    actions = CallTileActions(
                        onClick = { done += "enlarge" },
                        onWatch = null,
                        onStopWatching = stop,
                        onSwitchCamera = null,
                        onPreview = null,
                        onStopSharing = null,
                        onTurn = null,
                        onPopOut = null,
                        onFullscreen = null,
                    ),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }.use { tile ->
            val corner = Offset(280f, 20f)
            tile.settle()
            for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) {
                tile.scene.sendPointerEvent(type, corner)
                tile.settle()
            }
        }
    }

    @Test
    fun corner_watchedScreen_stopsWatchingOnly() {
        clickCorner(CallTileContent.Screen)
        assertEquals(listOf("stop watching"), done)
    }

    @Test
    fun corner_camera_isPartOfTheTile() {
        clickCorner(CallTileContent.Camera)
        assertEquals(listOf("enlarge"), done)
    }
}
