@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.session

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import yapyap.composeapp.generated.resources.Res

/**
 * Rings in the open app with the bundled ringtone, silent when the phone is, and with the notification chime during
 * another call; iOS gives no app the phone's own ringtone. Outside the app the notification rings ([IosCallSink]).
 */
class IosCallRinger : CallRinger {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val wanted = MutableStateFlow<RingSound?>(null)

    init {
        scope.launch {
            wanted.collectLatest { sound ->
                runGuarded {
                    when (sound) {
                        RingSound.RINGTONE -> playSound("files/ringtone.wav", loop = true)
                        RingSound.CALL_WAITING -> playSound("files/notification.wav", loop = false)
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

/** Plays the bundled WAV at [path], over and over with [loop], until cancelled. */
private suspend fun playSound(path: String, loop: Boolean) {
    val wav = Res.readBytes(path)
    val data = wav.usePinned { NSData.dataWithBytes(it.addressOf(0), wav.size.convert()) }
    val player = AVAudioPlayer(data = data, error = null).apply { if (loop) numberOfLoops = -1 }
    try {
        player.play()
        awaitCancellation()
    } finally {
        player.stop()
    }
}
