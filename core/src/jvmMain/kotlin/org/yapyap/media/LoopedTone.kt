package org.yapyap.media

import dev.onvoid.webrtc.media.audio.AudioDevice
import dev.onvoid.webrtc.media.audio.AudioDeviceModule

/**
 * [samples], one channel at [TONE_SAMPLE_RATE], played over and over beside the call's own audio. The call's audio
 * module plays only what connections receive, so this has a module of its own.
 */
internal class LoopedTone(private val samples: ShortArray) {
    private var module: AudioDeviceModule? = null

    // Frames handed out; the module's thread counts them, and one module plays at a time.
    @Volatile
    private var played = 0L

    /** Plays on [device] from here on, going on where it was; plays nowhere when it throws. */
    fun moveTo(device: AudioDevice) {
        stop()
        val next = AudioDeviceModule()
        module = next
        try {
            next.setPlayoutDevice(device)
            next.setAudioSource { buffer, frames, bytesPerFrame, _, rate -> fill(buffer, frames, bytesPerFrame, rate) }
            next.initPlayout()
            next.startPlayout()
        } catch (e: Exception) {
            stop()
            throw e
        }
    }

    /**
     * On Linux the module's thread may still be asking for a block after the module stopped, above all while a tone
     * starts, and disposing frees our source under it, which crashes the app (webrtc-java's AudioPlayer does just
     * that). Nothing tells when the thread is done, so it gets [LAST_BLOCK_MS].
     */
    fun stop() {
        val playing = module ?: return
        module = null
        playing.stopPlayout()
        Thread.sleep(LAST_BLOCK_MS)
        playing.dispose()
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

    private companion object {
        // Several of the 10 ms blocks the module plays.
        const val LAST_BLOCK_MS = 50L
    }
}
