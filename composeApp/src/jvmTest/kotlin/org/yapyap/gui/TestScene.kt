@file:OptIn(ExperimentalCoroutinesApi::class, ExperimentalComposeUiApi::class)

package org.yapyap.gui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.jetbrains.skia.Image

/** An offscreen scene, one pixel per dp, whose effects and frame times follow the virtual clock of [test]. */
class TestScene(
    private val test: TestScope,
    width: Int,
    height: Int,
    content: @Composable () -> Unit,
) : AutoCloseable {
    val scene =
        ImageComposeScene(width, height, Density(1f), StandardTestDispatcher(test.testScheduler), content)

    fun render(): Image = scene.render(test.currentTime * 1_000_000)

    /** Draws [frames] frames, 20 virtual milliseconds apart, running what each one starts. */
    fun settle(frames: Int = 4) = repeat(frames) {
        render()
        test.advanceTimeBy(20)
        test.runCurrent()
    }

    override fun close() = scene.close()
}
