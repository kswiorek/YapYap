package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class StillPictureTest {

    private val time = TestTimeSource()

    @Test
    fun passes_untilTheWaitIsOver_andAgainOnceNeeded() {
        val still = StillPicture(30.seconds, repeat = null, offerAgain = 1.seconds, time)

        time += 29.seconds
        assertTrue(still.passes())
        still.sendAgain()
        time += 29.seconds
        assertTrue(still.passes())
        time += 1.seconds
        assertFalse(still.passes())
        still.sendAgain()
        assertTrue(still.passes())
    }

    @Test
    fun passes_waitOverWithARepeat_onceEachRepeat() {
        val still = StillPicture(30.seconds, repeat = 1_500.milliseconds, offerAgain = 1.seconds, time)

        // The slowest share: its frames come a second apart.
        val passed = List(36) {
            time += 1.seconds
            still.passes()
        }

        assertEquals(List(29) { true } + listOf(false, true, false, true, false, true, false), passed)
    }

    /** The shades [kept] shows to a renderer that starts now. */
    private fun shown(kept: KeptPicture): List<Byte> = buildList {
        kept.show { frame -> addAll(ByteArray(frame.width * frame.height * 4).also(frame::writeBgra).distinct()) }
    }

    @Test
    fun show_beforeAnyFrame_showsNothing() {
        assertEquals(emptyList(), shown(KeptPicture(1.seconds, time)))
    }

    @Test
    fun offer_framesInARow_copiesOneEachInterval() {
        val kept = KeptPicture(1.seconds, time)

        kept.offer(PlainFrame(1))
        time += 999.milliseconds
        kept.offer(PlainFrame(2))
        assertEquals(listOf<Byte>(1), shown(kept))

        time += 1.milliseconds
        kept.offer(PlainFrame(3))
        assertEquals(listOf<Byte>(3), shown(kept))
    }
}
