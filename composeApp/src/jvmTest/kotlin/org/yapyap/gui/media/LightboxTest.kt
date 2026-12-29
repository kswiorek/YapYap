package org.yapyap.gui.media

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.jetbrains.skia.Bitmap
import org.yapyap.gui.TestScene
import org.yapyap.gui.files.FileActions
import org.yapyap.gui.prefs.AppearancePrefs
import org.yapyap.gui.theme.YapTheme
import org.yapyap.orchestrator.file.FileSource
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LightboxTest {
    /** Whether the image reaches further across than down, after each of [keys]. */
    private fun TestScope.wideAfter(keys: List<KeyEvent>): List<Boolean> = TestScene(this, 600, 600) {
        YapTheme(AppearancePrefs()) {
            CompositionLocalProvider(LocalYapImageLoader provides redImages()) {
                Lightbox(
                    LightboxMedia("cat.png", "image/png", 1, FileSource.LocalPath(Path("cat.png")), MediaKind.Image),
                    FileActions(this@wideAfter, "", "", "") {},
                    onClose = {},
                )
            }
        }
    }.use { scene ->
        scene.settle()
        keys.map { key ->
            scene.scene.sendKeyEvent(key)
            scene.settle()
            val picture = Bitmap.makeFromImage(scene.render())
            val across = (0 until 600).count { picture.getColor(it, 280) == RED }
            val down = (0 until 600).count { picture.getColor(300, it) == RED }
            across > down
        }
    }

    @Test
    fun image_rPressed_turnsAndTurnsBackWithShift() = runTest {
        val turn = KeyEvent(Key.R, KeyEventType.KeyDown)
        val back = KeyEvent(Key.R, KeyEventType.KeyDown, isShiftPressed = true)

        assertEquals(listOf(false, true, false), wideAfter(listOf(turn, turn, back)))
    }
}
