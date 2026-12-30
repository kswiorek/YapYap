package org.yapyap.media

import dev.onvoid.webrtc.media.audio.AudioDataAccess
import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.audio.AudioTrackSink
import dev.onvoid.webrtc.media.audio.CustomAudioSource

/**
 * Brings the voice [captured] hears to an even loudness, however quiet its microphone, and hands it on through [source]
 * (docs/modules/av/design.md §8.3). The gain control in the factory's own processing cannot: on a desktop it expects to
 * turn the system's microphone level, which libwebrtc no longer passes to it, and adds a few decibels by itself.
 */
internal class MicrophoneGain(private val captured: AudioTrack, config: MediaConfig) : AutoCloseable {
    val source = CustomAudioSource()

    private val processing = AudioProcessing().apply {
        applyConfig(
            AudioProcessingConfig().apply {
                gainControllerDigital.enabled = true
                gainControllerDigital.adaptiveDigital.enabled = true
                gainControllerDigital.adaptiveDigital.initialGainDb = config.microphoneInitialGainDb
            },
        )
    }
    private var louder = ByteArray(0)
    private var closed = false

    private val sink = AudioTrackSink { block, bitsPerSample, sampleRate, channels, frames ->
        pass(block, bitsPerSample, sampleRate, channels, frames)
    }

    init {
        captured.addSink(sink, AudioDataAccess.REUSED)
    }

    /** On the recording thread, for every 10 ms. */
    @Synchronized
    private fun pass(block: ByteArray, bitsPerSample: Int, sampleRate: Int, channels: Int, frames: Int) {
        if (closed) return
        if (louder.size != block.size) louder = ByteArray(block.size)
        val format = AudioProcessingStreamConfig(sampleRate, channels)
        val done = processing.processStream(block, format, format, louder) == 0
        source.pushAudio(if (done) louder else block, bitsPerSample, sampleRate, channels, frames)
    }

    override fun close() {
        // A block may still be on its way when this returns; [closed] stops it.
        captured.removeSink(sink)
        synchronized(this) {
            closed = true
            processing.dispose()
            source.dispose()
        }
    }
}
