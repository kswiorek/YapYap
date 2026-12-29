package org.yapyap.gui.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import yapyap.composeapp.generated.resources.Res
import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent

/** Plays the bundled chime. */
class JvmNotificationSound : NotificationSound {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun play() {
        scope.launch { runGuarded { playSound(CHIME) } }
    }
}

/** Plays the bundled WAV at [path] on the system's output and returns at its end; with [loop], plays until cancelled. */
suspend fun playSound(path: String, loop: Boolean = false): Unit = withContext(Dispatchers.IO) {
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
