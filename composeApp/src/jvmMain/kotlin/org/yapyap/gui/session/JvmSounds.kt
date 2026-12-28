package org.yapyap.gui.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import yapyap.composeapp.generated.resources.Res
import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent

private const val CHIME = "files/notification.wav"
private const val RINGTONE = "files/ringtone.wav"

/** Plays the bundled chime. */
class JvmNotificationSound : NotificationSound {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun play() {
        scope.launch { runGuarded { playSound(CHIME) } }
    }
}

/** Rings with the bundled ringtone, and with the notification chime during another call. */
class JvmCallRinger : CallRinger {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wanted = MutableStateFlow<RingSound?>(null)

    init {
        scope.launch {
            wanted.collectLatest { sound ->
                runGuarded {
                    when (sound) {
                        RingSound.RINGTONE -> playSound(RINGTONE, loop = true)
                        RingSound.CALL_WAITING -> playSound(CHIME)
                        null -> Unit
                    }
                }
            }
        }
    }

    override fun play(sound: RingSound?) {
        wanted.value = sound
    }
}

/** Plays the bundled WAV at [path] on the system's output and returns at its end; with [loop], plays until cancelled. */
private suspend fun playSound(path: String, loop: Boolean = false) {
    val wav = Res.readBytes(path)
    AudioSystem.getAudioInputStream(ByteArrayInputStream(wav)).use { stream ->
        AudioSystem.getClip().use { clip ->
            val ended = CompletableDeferred<Unit>()
            clip.addLineListener { if (it.type == LineEvent.Type.STOP) ended.complete(Unit) }
            clip.open(stream)
            if (loop) clip.loop(Clip.LOOP_CONTINUOUSLY) else clip.start()
            ended.await()
        }
    }
}
