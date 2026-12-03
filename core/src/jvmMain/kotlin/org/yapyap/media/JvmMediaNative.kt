package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.Device
import dev.onvoid.webrtc.media.DeviceChangeListener
import dev.onvoid.webrtc.media.MediaDevices
import io.ktor.client.webrtc.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn

/**
 * The desktop media stack: Ktor's JVM engine on the webrtc-java [factory] this object owns, and the devices
 * webrtc-java lists. Local tracks must be built on [factory] (docs/av/design.md §8.1). No device track is opened
 * yet (Ktor's default track factory would open the default microphone); closing it closes the engine and
 * disposes the factory.
 */
internal class JvmMediaNative(
    internal val factory: PeerConnectionFactory = PeerConnectionFactory(),
) : MediaNative {

    override val engine: WebRtcEngine = JvmWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoMediaTracks
    }

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        trySend(listDevices())
        val listener = object : DeviceChangeListener {
            override fun deviceConnected(device: Device) {
                trySend(listDevices())
            }

            override fun deviceDisconnected(device: Device) {
                trySend(listDevices())
            }
        }
        MediaDevices.addDeviceChangeListener(listener)
        awaitClose { MediaDevices.removeDeviceChangeListener(listener) }
    }.flowOn(Dispatchers.IO)

    override fun close() {
        engine.close()
        factory.dispose()
    }

    private fun listDevices(): List<MediaDevice> =
        MediaDevices.getAudioCaptureDevices().map { it.toMediaDevice(MediaDeviceKind.MIC) } +
                MediaDevices.getAudioRenderDevices().map { it.toMediaDevice(MediaDeviceKind.SPEAKER) } +
                MediaDevices.getVideoCaptureDevices().map { it.toMediaDevice(MediaDeviceKind.CAMERA) }

    /** Kind-prefixed: a microphone and a speaker of one sound card may share a descriptor. */
    private fun Device.toMediaDevice(kind: MediaDeviceKind) =
        MediaDevice(MediaDeviceId("${kind.name.lowercase()}:$descriptor"), kind, name)
}

/** Tracks come with the media work (docs/av/plan.md 3.8); until then, asking the engine for one is a bug. */
private object NoMediaTracks : MediaTrackFactory {
    override suspend fun createAudioTrack(constraints: WebRtcMedia.AudioTrackConstraints): WebRtcMedia.AudioTrack =
        error("Media tracks are not supported yet")

    override suspend fun createVideoTrack(constraints: WebRtcMedia.VideoTrackConstraints): WebRtcMedia.VideoTrack =
        error("Media tracks are not supported yet")
}
