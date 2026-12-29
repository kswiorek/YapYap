package org.yapyap.gui.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** The bundled notification chime. */
internal const val CHIME = "files/notification.wav"
private const val RINGTONE = "files/ringtone.wav"

/**
 * Rings with the bundled ringtone, and with the notification chime during another call. [playSound] plays the bundled
 * WAV at a path, over and over when asked to, until it is cancelled.
 */
class BundledCallRinger(private val playSound: suspend (path: String, loop: Boolean) -> Unit) : CallRinger {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wanted = MutableStateFlow<RingSound?>(null)

    init {
        scope.launch {
            wanted.collectLatest { sound ->
                runGuarded {
                    when (sound) {
                        RingSound.RINGTONE -> playSound(RINGTONE, true)
                        RingSound.CALL_WAITING -> playSound(CHIME, false)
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
