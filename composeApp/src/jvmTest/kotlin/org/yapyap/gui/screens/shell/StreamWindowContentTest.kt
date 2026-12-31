package org.yapyap.gui.screens.shell

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.gui.media.Turn
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class StreamWindowContentTest {
    private val done = mutableListOf<String>()

    private fun TestScope.window(test: Window.() -> Unit) = TestScene(this, 800, 450) {
        StreamWindowContent(
            video = null,
            show = { _, _ -> null },
            turn = Turn.None,
            settings = StreamActions("Ann's screen", 1.0, 2.0, {}, {}),
            buttons = StreamBarButtons(onTurn = {}, onToggleFullscreen = { done += "fullscreen" }, fullscreen = true),
            hiddenPointer = PointerIcon.Default,
            onClose = { done += "close" },
            microphone = null,
        )
    }.use { Window(it).test() }

    private class Window(private val scene: TestScene) {
        private fun picture() = assertNotNull(scene.render().encodeToData()).bytes.toList()

        /** The bar's place in the picture without it, as it is long after the window opened. */
        private val bare: List<Byte>

        init {
            wait(CONTROLS_AWAY)
            bare = picture()
        }

        val barShown: Boolean get() = picture() != bare

        fun wait(frames: Int) = scene.settle(frames)

        fun move(x: Float, y: Float) {
            scene.scene.sendPointerEvent(PointerEventType.Move, Offset(x, y))
            scene.settle(FADE)
        }

        fun press(key: Key) = scene.scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
    }

    @Test
    fun bar_pointerMovesThenRests_showsThenGoes() = runTest {
        window {
            move(300f, 100f)
            assertTrue(barShown)

            wait(CONTROLS_AWAY)
            assertFalse(barShown)

            move(310f, 100f)
            assertTrue(barShown)
        }
    }

    @Test
    fun bar_pointerRestsOnIt_stays() = runTest {
        window {
            move(300f, 100f)
            move(300f, 430f)
            wait(CONTROLS_AWAY)

            assertTrue(barShown)
        }
    }

    @Test
    fun keys_escAndF11_closeAndToggleFullscreen() = runTest {
        window {
            press(Key.F11)
            press(Key.Escape)

            assertEquals(listOf("fullscreen", "close"), done)
        }
    }

    private companion object {
        /** In frames of 20 ms: longer than a fade, and than the controls stay with the fade after. */
        const val FADE = 40
        const val CONTROLS_AWAY = 220
    }
}
