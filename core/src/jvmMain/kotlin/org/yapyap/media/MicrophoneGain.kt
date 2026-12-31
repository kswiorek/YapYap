package org.yapyap.media

import dev.onvoid.webrtc.media.audio.AudioDataAccess
import dev.onvoid.webrtc.media.audio.AudioProcessing
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.audio.AudioTrackSink
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Brings the voice [captured] hears to an even loudness, however quiet its microphone, unless [autoGain] is off, then
 * amplifies it by the user's [inputGain], and hands it on through [source] (docs/modules/av/design.md §8.3). The gain
 * control in the factory's own processing cannot even it out: on a desktop it expects to turn the system's microphone
 * level, which libwebrtc no longer passes to it, and adds a few decibels by itself.
 */
internal class MicrophoneGain(
    private val captured: AudioTrack,
    autoGain: AutoGain,
    inputGain: InputGain,
    config: MediaConfig,
) : AutoCloseable {
    val source = CustomAudioSource()

    private val processing = if (autoGain == AutoGain.OFF) null else AudioProcessing().apply {
        applyConfig(
            AudioProcessingConfig().apply {
                gainControllerDigital.enabled = true
                gainControllerDigital.adaptiveDigital.enabled = true
                gainControllerDigital.adaptiveDigital.initialGainDb = config.microphoneInitialGainDb
                if (autoGain == AutoGain.STRONG) {
                    gainControllerDigital.adaptiveDigital.maxOutputNoiseLevelDbfs = config.strongGainNoiseDbfs
                }
            },
        )
    }
    private val amplify = inputGain.Stage()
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
        val done = processing != null && processing.processStream(block, format, format, louder) == 0
        if (!done) block.copyInto(louder)
        val samples = ByteBuffer.wrap(louder).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        amplify.process(
            frames,
            channels,
            read = { frame, channel -> samples[frame * channels + channel].toFloat() },
            write = { frame, channel, sample -> samples.put(frame * channels + channel, sample.roundToInt().toShort()) },
        )
        source.pushAudio(louder, bitsPerSample, sampleRate, channels, frames)
    }

    override fun close() {
        // A block may still be on its way when this returns; [closed] stops it.
        captured.removeSink(sink)
        synchronized(this) {
            closed = true
            processing?.dispose()
            source.dispose()
        }
    }
}
