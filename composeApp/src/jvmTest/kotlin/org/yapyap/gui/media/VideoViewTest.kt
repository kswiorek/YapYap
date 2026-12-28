package org.yapyap.gui.media

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Bitmap
import org.yapyap.media.VideoFrame
import org.yapyap.media.VideoSubscription
import org.yapyap.protocol.LocalSourceId
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class VideoViewTest {

    private class Shade(private val shade: Int) : VideoFrame {
        override val width = 8
        override val height = 8

        override fun writeBgra(into: ByteArray) {
            for (i in 0 until width * height) {
                into.fill(shade.toByte(), 4 * i, 4 * i + 3)
                into[4 * i + 3] = -1
            }
        }
    }

    /** The pictures drawn for [count] frames, each of its own colour and sent from a thread as the media stack's. */
    private fun distinctRenders(count: Int, mirrored: Boolean, cropped: Boolean): Int {
        var send: ((VideoFrame) -> Unit)? = null
        var closed = false
        val show: ShowVideo = { _, frames ->
            send = frames
            object : VideoSubscription {
                override fun close() {
                    closed = true
                }
            }
        }
        val video = Video.Local(LocalSourceId(Uuid.random()))
        val scene = ImageComposeScene(40, 20) { VideoView(video, show, mirrored, Modifier.fillMaxSize(), cropped) }
        var time = 0L
        fun draw(): Int {
            time += 20_000_000
            val picture = Bitmap.makeFromImage(scene.render(time))
            return assertNotNull(picture.readPixels()).contentHashCode()
        }
        val renders = mutableSetOf(draw())
        val frames = assertNotNull(send)
        for (n in 1..count) {
            thread { frames(Shade(n * 37)) }.join()
            // A new frame is taken in by one render and may be drawn only by a later one.
            var picture = draw()
            var more = 3
            while (picture in renders && more-- > 0) picture = draw()
            renders += picture
        }
        scene.close()
        assertTrue(closed, "the frames go on after the view is gone")
        return renders.size - 1 // without the picture before the first frame
    }

    /** A wide frame whose left half is white and its right half black. */
    private object HalfWhite : VideoFrame {
        override val width = 40
        override val height = 20

        override fun writeBgra(into: ByteArray) {
            for (i in 0 until width * height) {
                into.fill(if (i % width < width / 2) -1 else 0, 4 * i, 4 * i + 3)
                into[4 * i + 3] = -1
            }
        }
    }

    @Test
    fun videoView_turned_fitsOnItsSideAndTellsItsShape() {
        val shapes = mutableMapOf<Turn, Float>()
        // Where the white half ends up in a view of 40 x 40, by the middle of each edge of the picture.
        val white = Turn.entries.associateWith { turn ->
            val show: ShowVideo = { _, frames ->
                frames(HalfWhite)
                null
            }
            val scene = ImageComposeScene(40, 40) {
                VideoView(
                    Video.Local(LocalSourceId(Uuid.random())), show, mirrored = false, Modifier.fillMaxSize(),
                    cropped = false, turn = turn, onShape = { shapes[turn] = it },
                )
            }
            repeat(4) { scene.render(it * 20_000_000L) }
            val picture = Bitmap.makeFromImage(scene.render(100_000_000L))
            scene.close()
            mapOf("left" to (3 to 20), "right" to (36 to 20), "top" to (20 to 3), "bottom" to (20 to 36))
                .filterValues { (x, y) -> picture.getColor(x, y) == -1 }.keys
        }

        assertEquals(
            mapOf(
                Turn.None to setOf("left"),
                Turn.Quarter to setOf("top"),
                Turn.Half to setOf("right"),
                Turn.ThreeQuarters to setOf("bottom"),
            ),
            white,
        )
        assertEquals(mapOf(Turn.None to 2f, Turn.Quarter to 0.5f, Turn.Half to 2f, Turn.ThreeQuarters to 0.5f), shapes)
    }

    @Test
    fun offer_notDrawnForAWhile_stillTakesTheNewest() {
        val time = TestTimeSource()
        val picture = VideoPicture(time)
        fun taken(shade: Int): Boolean {
            val before = picture.latest.value
            picture.offer(Shade(shade))
            return picture.latest.value !== before
        }

        assertTrue(taken(1))
        assertFalse(taken(2))
        time += 1.seconds
        assertTrue(taken(3))
        assertFalse(taken(4))
        picture.draw {}
        assertTrue(taken(5))
    }

    @Test
    fun offer_nextFrame_freesThePictureBefore() {
        val picture = VideoPicture()
        val drawn = mutableListOf<Bitmap>()
        repeat(5) { n ->
            picture.offer(Shade(n))
            picture.draw { drawn += it.asSkiaBitmap() }
        }

        assertEquals(listOf(true, true, true, true, false), drawn.map { it.isClosed })
    }

    @Test
    fun videoView_framesKeepComing_drawsEachNewOne() {
        for (mirrored in listOf(false, true)) {
            for (cropped in listOf(false, true)) {
                assertEquals(6, distinctRenders(6, mirrored, cropped), "mirrored=$mirrored cropped=$cropped")
            }
        }
    }
}
