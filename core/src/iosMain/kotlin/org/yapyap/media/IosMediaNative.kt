package org.yapyap.media

import io.ktor.client.webrtc.IosWebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Duration

/**
 * iOS's media stack: Ktor's engine, for connections that carry data only. Calls are not built on iOS yet
 * (docs/greenfield/ios.md), and the GUI offers none: no device is listed, and opening one fails.
 */
internal class IosMediaNative : MediaNative {
    override val engine: WebRtcEngine = IosWebRtc.create { }

    override fun devices(): Flow<List<MediaDevice>> = flowOf(emptyList())

    override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack = notBuilt()

    override fun screens(): List<MediaDevice> = emptyList()

    override suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        content: VideoContent,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack =
        throw MediaDeviceGoneException(device)

    override fun limitedTrack(
        track: WebRtcMedia.VideoTrack,
        content: VideoContent,
        limit: StreamLimit,
    ): WebRtcMedia.VideoTrack = error("iOS opens no video")

    override fun hardwareVideoCodecs(): Set<VideoCodec> = emptySet()

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack = notBuilt()

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit = notBuilt()

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected microphone $device" }
    }

    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected speaker $device" }
    }

    override fun playTone(samples: ShortArray?) {
        if (samples != null) notBuilt()
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) = notBuilt()

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? = null

    override fun close() = engine.close()

    private fun notBuilt(): Nothing = throw UnsupportedOperationException("Media is not built on iOS yet")
}
