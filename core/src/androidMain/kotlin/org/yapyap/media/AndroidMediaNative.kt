package org.yapyap.media

import android.content.Context
import io.ktor.client.webrtc.AndroidWebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.webrtc.PeerConnectionFactory
import kotlin.time.Duration

/**
 * Android's media stack, the engine only: Ktor's Android engine on a PeerConnectionFactory this object owns, which
 * data channels and large files need. Calls are not built on Android yet (docs/mobile/plan.md, phase 8): it lists no
 * devices, opening a source throws, and the voice detector never reports. Closing this closes the engine, then
 * disposes the factory.
 */
internal class AndroidMediaNative(context: Context) : MediaNative {
    private val factory: PeerConnectionFactory = run {
        initializeWebRtc(context)
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    override val engine: WebRtcEngine = AndroidWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoEngineTracks
    }

    override fun devices(): Flow<List<MediaDevice>> = flowOf(emptyList())

    override suspend fun openMic(options: AudioOptions): WebRtcMedia.AudioTrack = notBuilt()

    override fun screens(): List<MediaDevice> = emptyList()

    override suspend fun openVideo(device: MediaDeviceId, format: VideoFormat): WebRtcMedia.VideoTrack = notBuilt()

    override fun hardwareVideoCodecs(): Set<VideoCodec> = emptySet()

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio): WebRtcMedia.AudioTrack = notBuilt()

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit = notBuilt()

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected microphone $device" }
    }

    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected speaker $device" }
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double): Unit = notBuilt()

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean> = emptyFlow()

    override fun close() {
        engine.close()
        factory.dispose()
    }

    private fun notBuilt(): Nothing = throw UnsupportedOperationException("Calls are not built on Android yet")

    private companion object {
        private var initialized = false

        /** libwebrtc's process-wide setup, once, before the first factory. */
        @Synchronized
        fun initializeWebRtc(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .createInitializationOptions(),
            )
            initialized = true
        }
    }
}
