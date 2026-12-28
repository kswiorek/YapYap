package org.yapyap.gui.media

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import org.jetbrains.skia.Bitmap
import org.yapyap.gui.state.awaitSignal
import org.yapyap.orchestrator.file.FileSource

class AnimatedImageTest {

    /**
     * The colours [file] fills the scene with, in the order they first appear, and its errors. It is read and decoded on
     * other threads, so the scene's own tasks are run as they arrive, with a frame after each, until [done].
     */
    private fun play(file: ByteArray, done: (Set<Int>, Int) -> Boolean): Pair<Set<Int>, Int> {
        val path = Files.createTempFile("animated", ".gif")
        Files.write(path, file)
        val tasks = Channel<Runnable>(Channel.UNLIMITED)
        val queue = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                tasks.trySend(block)
            }
        }
        var errors = 0
        val scene = ImageComposeScene(8, 8, coroutineContext = queue) {
            AnimatedImage(
                FileSource.LocalPath(Path(path.toString())),
                contentDescription = "",
                contentScale = ContentScale.FillBounds,
                onError = { errors++ },
                modifier = Modifier.fillMaxSize(),
            )
        }
        val colors = linkedSetOf<Int>()
        var time = 0L
        fun draw() {
            time += 100_000_000
            val color = Bitmap.makeFromImage(scene.render(time)).getColor(4, 4)
            if (color != 0) colors += color
        }
        runBlocking {
            awaitSignal {
                draw()
                while (!done(colors, errors)) {
                    tasks.receive().run()
                    draw()
                }
            }
        }
        scene.close()
        Files.delete(path)
        return colors to errors
    }

    @Test
    fun animatedImage_startsWithABlackFrame_drawsTheLaterOnesToo() {
        val (colors, errors) = play(gif(BLACK, RED, BLUE)) { colors, _ -> colors.size == 3 }

        assertEquals(setOf(BLACK, RED, BLUE), colors)
        assertEquals(0, errors)
    }

    @Test
    fun animatedImage_singleFrame_isShown() {
        assertEquals(setOf(RED) to 0, play(gif(RED)) { colors, _ -> colors.isNotEmpty() })
    }

    @Test
    fun animatedImage_notAnImage_reportsTheErrorOnce() {
        val (colors, errors) = play("not a GIF".encodeToByteArray()) { _, errors -> errors > 0 }

        assertTrue(colors.isEmpty())
        assertEquals(1, errors)
    }

    /** A looping GIF of one pixel that shows each of [colors], from its table of four, for 50 ms. */
    private fun gif(vararg colors: Int): ByteArray {
        val table = listOf(BLACK, RED, BLUE, BLACK)
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        val start = "GIF89a".encodeToByteArray() + bytes(1, 0, 1, 0, 0x91, 0, 0) +
                table.flatMap { listOf(it shr 16, it shr 8, it) }.map { it.toByte() } +
                bytes(0x21, 0xFF, 11) + "NETSCAPE2.0".encodeToByteArray() + bytes(3, 1, 0, 0, 0)
        val frames = colors.map { color ->
            // LZW with 3-bit codes, lowest bit first: clear (4), the table's index, end (5).
            val data = 4 or (table.indexOf(color) shl 3) or (5 shl 6)
            bytes(0x21, 0xF9, 4, 4, 5, 0, 0, 0) + bytes(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0) +
                    bytes(2, 2, data, data shr 8, 0)
        }
        return frames.fold(start) { all, frame -> all + frame } + bytes(0x3B)
    }

    private companion object {
        const val BLACK = 0xFF000000.toInt()
        const val RED = 0xFFFF0000.toInt()
        const val BLUE = 0xFF0000FF.toInt()
    }
}
