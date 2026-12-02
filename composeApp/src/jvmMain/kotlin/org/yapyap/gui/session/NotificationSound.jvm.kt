package org.yapyap.gui.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import yapyap.composeapp.generated.resources.Res
import java.io.ByteArrayInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.LineEvent

private const val SOUND_PATH = "files/notification.wav"

/** Plays the bundled chime on a background thread through a one-shot [Clip] that closes itself when done. */
class JvmNotificationSound : NotificationSound {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun play() {
        scope.launch {
            runGuarded { playClip(Res.readBytes(SOUND_PATH)) }
        }
    }

    private fun playClip(wav: ByteArray) {
        AudioSystem.getAudioInputStream(ByteArrayInputStream(wav)).use { stream ->
            val clip = AudioSystem.getClip()
            try {
                clip.addLineListener { if (it.type == LineEvent.Type.STOP) clip.close() }
                clip.open(stream)
                clip.start()
            } catch (e: Exception) {
                clip.close()
                throw e
            }
        }
    }
}
