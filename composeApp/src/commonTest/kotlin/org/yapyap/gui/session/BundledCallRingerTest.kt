package org.yapyap.gui.session

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class BundledCallRingerTest {

    private val heard = Channel<String>(Channel.UNLIMITED)
    private val ringer = BundledCallRinger { path, loop ->
        val sound = path.substringAfterLast('/') + if (loop) " looped" else ""
        heard.send(sound)
        try {
            awaitCancellation()
        } finally {
            heard.trySend("$sound stopped")
        }
    }

    @Test
    fun play_anotherSound_stopsTheOneBefore() = runTest {
        ringer.play(RingSound.RINGTONE)
        assertEquals("ringtone.wav looped", heard.receive())

        ringer.play(RingSound.CALL_WAITING)
        assertEquals("ringtone.wav looped stopped", heard.receive())
        assertEquals("notification.wav", heard.receive())
    }

    @Test
    fun play_null_stops() = runTest {
        ringer.play(RingSound.RINGTONE)
        assertEquals("ringtone.wav looped", heard.receive())

        ringer.play(null)
        assertEquals("ringtone.wav looped stopped", heard.receive())
    }
}
