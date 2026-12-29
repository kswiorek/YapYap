@file:OptIn(ExperimentalForeignApi::class)

package org.yapyap.gui.session

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.awaitCancellation
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import yapyap.composeapp.generated.resources.Res

/**
 * Plays the bundled WAV at [path], over and over with [loop], until cancelled; silent when the phone is. It rings in the
 * open app, as iOS gives no app the phone's own ringtone; outside the app the notification rings ([IosCallSink]).
 */
suspend fun playSound(path: String, loop: Boolean) {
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
