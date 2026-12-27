package org.yapyap.media

import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioPlayer

/**
 * [samples], one channel at [TONE_SAMPLE_RATE], played over and over beside the call's own audio. The call's audio
 * module plays only what connections receive, so this has a player of its own.
 */
internal class LoopedTone(private val samples: ShortArray) {
    private var player: AudioPlayer? = null

    // Frames handed out; the player's thread counts them, and one player runs at a time.
    @Volatile
    private var played = 0L

    /** Plays on [device] from here on, going on where it was; plays nowhere when it throws. */
    fun moveTo(device: AudioDevice) {
        stop()
        val next = AudioPlayer()
        next.setAudioDevice(device)
        next.setAudioSource { buffer, frames, bytesPerFrame, _, rate -> fill(buffer, frames, bytesPerFrame, rate) }
        player = next
        try {
            next.start()
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    fun stop() {
        player?.stop()
        player = null
    }

    private fun fill(buffer: ByteArray, frames: Int, bytesPerFrame: Int, rate: Int): Int {
        val start = played
        for (frame in 0 until frames) {
            val sample = samples[((start + frame) * TONE_SAMPLE_RATE / rate % samples.size).toInt()].toInt()
            // The same in every channel, low byte first.
            for (at in frame * bytesPerFrame until (frame + 1) * bytesPerFrame step Short.SIZE_BYTES) {
                buffer[at] = sample.toByte()
                buffer[at + 1] = (sample shr Byte.SIZE_BITS).toByte()
            }
        }
        played = start + frames
        return frames
    }
}
