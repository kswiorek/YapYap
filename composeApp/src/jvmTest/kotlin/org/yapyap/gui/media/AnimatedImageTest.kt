package org.yapyap.gui.media

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import kotlinx.io.files.Path
import org.jetbrains.skia.Bitmap
import org.yapyap.orchestrator.file.FileSource
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnimatedImageTest {

    /** The colours [file] fills the scene with over a second and a half, in the order they first appear, and its errors. */
    private fun play(file: ByteArray): Pair<Set<Int>, Int> {
        val path = Files.createTempFile("animated", ".gif")
        Files.write(path, file)
        var errors = 0
        val scene = ImageComposeScene(8, 8) {
            AnimatedImage(
                FileSource.LocalPath(Path(path.toString())),
                contentDescription = "",
                contentScale = ContentScale.FillBounds,
                onError = { errors++ },
                modifier = Modifier.fillMaxSize(),
            )
        }
        val colors = linkedSetOf<Int>()
        val start = System.nanoTime()
        repeat(150) {
            colors += Bitmap.makeFromImage(scene.render(System.nanoTime() - start)).getColor(4, 4)
            Thread.sleep(10)
        }
        scene.close()
        Files.delete(path)
        return colors.filter { it != 0 }.toSet() to errors
    }

    @Test
    fun animatedImage_startsWithABlackFrame_drawsTheLaterOnesToo() {
        val (colors, errors) = play(gif(BLACK, RED, BLUE))

        assertEquals(setOf(BLACK, RED, BLUE), colors)
        assertEquals(0, errors)
    }

    @Test
    fun animatedImage_singleFrame_isShown() {
        assertEquals(setOf(RED) to 0, play(gif(RED)))
    }

    @Test
    fun animatedImage_notAnImage_reportsTheErrorOnce() {
        val (colors, errors) = play("not a GIF".encodeToByteArray())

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
