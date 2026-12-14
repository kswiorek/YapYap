package org.yapyap.media

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.ktor.client.webrtc.AndroidWebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.media.AndroidAudioTrack
import io.ktor.client.webrtc.media.getNative
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.envelopes.MediaRole
import kotlin.time.Duration

/**
 * Android's media stack, voice only (docs/av/design.md §8.3): Ktor's Android engine on a PeerConnectionFactory this
 * object owns, built around a [JavaAudioDeviceModule] that records and plays out for every connection, with the
 * phone's own echo canceller and noise suppressor where it has them. libwebrtc starts recording and playout when the
 * first stream needs them.
 *
 * The outputs are the phone's communication devices (earpiece, loudspeaker, a headset, Bluetooth), switched through
 * [AudioManager] while playout runs, and handed back to the system when it stops; the microphone follows the output
 * (a headset's own, or the phone's), so no input is listed. Video,
 * screens and desktop sound are not built here: no camera is listed and opening one finds it gone. The library has no
 * voice detector, so [voiceActivity] is null.
 *
 * Closing this closes the engine, then disposes the factory and releases the audio module.
 */
internal class AndroidMediaNative(context: Context) : MediaNative {
    private val context: Context = context.applicationContext
    private val audioManager: AudioManager = this.context.getSystemService(AudioManager::class.java)

    /** The output chosen for calls, null for the system's; applied while [playing]. */
    @Volatile
    private var playoutDevice: MediaDeviceId? = null

    @Volatile
    private var playing = false

    private val audioModule: JavaAudioDeviceModule = run {
        initializeWebRtc(this.context)
        JavaAudioDeviceModule.builder(this.context)
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .setAudioRecordErrorCallback(AudioErrors)
            .setAudioTrackErrorCallback(AudioErrors)
            .setAudioTrackStateCallback(PlayoutRoute())
            .createAudioDeviceModule()
    }

    private val factory: PeerConnectionFactory =
        PeerConnectionFactory.builder().setAudioDeviceModule(audioModule).createPeerConnectionFactory()

    override val engine: WebRtcEngine = AndroidWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoEngineTracks
    }

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        // Registering reports the devices already connected as added, so the first listing comes from it too.
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                trySend(outputs())
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                trySend(outputs())
            }
        }
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        awaitClose { audioManager.unregisterAudioDeviceCallback(callback) }
    }.distinctUntilChanged()

    override suspend fun openMic(options: AudioOptions): WebRtcMedia.AudioTrack {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "No permission to record audio"
        }
        // The phone's suppressor, where the module uses one; libwebrtc's own processing follows the constraints.
        audioModule.setNoiseSuppressorEnabled(options.noiseSuppression)
        val constraints = MediaConstraints().apply {
            mandatory += MediaConstraints.KeyValuePair("googEchoCancellation", options.echoCancellation.toString())
            mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", options.noiseSuppression.toString())
            mandatory += MediaConstraints.KeyValuePair("googAutoGainControl", options.autoGainControl.toString())
            mandatory += MediaConstraints.KeyValuePair("googHighpassFilter", "true")
        }
        val source = factory.createAudioSource(constraints)
        val track = factory.createAudioTrack(MediaRole.MIC.trackId, source)
        // Closing releases our reference to the track, then the source's; a sender still holding them keeps its own.
        return AndroidAudioTrack(track, onDispose = { source.dispose() })
    }

    override fun screens(): List<MediaDevice> = emptyList()

    override suspend fun openVideo(device: MediaDeviceId, format: VideoFormat): WebRtcMedia.VideoTrack =
        throw MediaDeviceGoneException(device)

    override fun hardwareVideoCodecs(): Set<VideoCodec> = emptySet()

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio): WebRtcMedia.AudioTrack =
        throw UnsupportedOperationException("No desktop sound capture on Android")

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit =
        throw UnsupportedOperationException("Video is not built on Android yet")

    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null) { "No connected microphone $device: Android's follows the output" }
    }

    /**
     * Plays calls on [device] (null: where Android routes them, a headset when one is connected), now if playout runs,
     * otherwise once it starts. A device already gone throws while playout runs; one gone by the time playout starts
     * leaves the call on the system's route.
     */
    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        playoutDevice = device
        if (playing) route(device)
    }

    /**
     * Routes the communication audio to [device], or hands it back to the system for null. From Android 12 through the
     * communication device; before it, the loudspeaker is the speakerphone and Bluetooth is SCO.
     */
    private fun route(device: MediaDeviceId?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (device == null) {
                audioManager.clearCommunicationDevice()
                return
            }
            val chosen = audioManager.availableCommunicationDevices.firstOrNull { it.toOutput()?.id == device }
                ?: throw IllegalArgumentException("No connected speaker $device")
            check(audioManager.setCommunicationDevice(chosen)) { "Android refused to route calls to $device" }
        } else {
            val route = device?.let { id ->
                outputs().firstOrNull { it.id == id }?.route ?: throw IllegalArgumentException("No connected speaker $id")
            }
            routeBeforeAndroid12(route)
        }
    }

    @Suppress("DEPRECATION")
    private fun routeBeforeAndroid12(route: AudioRoute?) {
        audioManager.isSpeakerphoneOn = route == AudioRoute.LOUDSPEAKER
        if (route == AudioRoute.BLUETOOTH) {
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
        } else if (audioManager.isBluetoothScoOn) {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
        }
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        track.getNative().setVolume(volume)
    }

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? = null

    override fun close() {
        engine.close()
        factory.dispose()
        audioModule.release()
    }

    /** The outputs a call can use now, one per route and device. */
    private fun outputs(): List<MediaDevice> {
        val candidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        return candidates.mapNotNull { it.toOutput() }.distinctBy { it.id }
    }

    /** Routes calls to the chosen output when playout starts, and hands the route back to the system when it stops. */
    private inner class PlayoutRoute : JavaAudioDeviceModule.AudioTrackStateCallback {
        override fun onWebRtcAudioTrackStart() {
            playing = true
            try {
                route(playoutDevice)
            } catch (e: IllegalArgumentException) {
                AudioErrors.log("The chosen output is gone", e.message.orEmpty())
            } catch (e: IllegalStateException) {
                AudioErrors.log("The chosen output was refused", e.message.orEmpty())
            }
        }

        override fun onWebRtcAudioTrackStop() {
            playing = false
            route(null)
        }
    }

    private companion object {
        private var initialized = false

        /** libwebrtc's process-wide setup, once, before the first audio module or factory. */
        @Synchronized
        fun initializeWebRtc(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
            )
            initialized = true
        }
    }
}

/**
 * This device as an output a call can use, or null for one it cannot (a TV over HDMI, a media-only Bluetooth
 * profile). Built-in outputs have stable ids and no label; a headset's id carries its address, or its name when it has
 * none, so a saved choice finds it again when it reconnects.
 */
private fun AudioDeviceInfo.toOutput(): MediaDevice? {
    val route = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.LOUDSPEAKER
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET ->
            AudioRoute.HEADSET

        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HEARING_AID,
            -> AudioRoute.BLUETOOTH

        else -> return null
    }
    val id = when (route) {
        AudioRoute.EARPIECE -> "speaker:earpiece"
        AudioRoute.LOUDSPEAKER -> "speaker:loudspeaker"
        AudioRoute.HEADSET, AudioRoute.BLUETOOTH -> "speaker:${route.name.lowercase()}:${address.ifBlank { productName }}"
    }
    val label = when (route) {
        AudioRoute.EARPIECE, AudioRoute.LOUDSPEAKER -> ""
        AudioRoute.HEADSET, AudioRoute.BLUETOOTH -> productName?.toString().orEmpty()
    }
    return MediaDevice(MediaDeviceId(id), MediaDeviceKind.SPEAKER, label, route = route)
}

/** The audio module's recording and playout failures, logged: the call goes on without that direction. */
private object AudioErrors : JavaAudioDeviceModule.AudioRecordErrorCallback, JavaAudioDeviceModule.AudioTrackErrorCallback {
    override fun onWebRtcAudioRecordInitError(errorMessage: String) = log("Recording did not start", errorMessage)

    override fun onWebRtcAudioRecordStartError(
        errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
        errorMessage: String,
    ) = log("Recording did not start", "$errorCode: $errorMessage")

    override fun onWebRtcAudioRecordError(errorMessage: String) = log("Recording failed", errorMessage)

    override fun onWebRtcAudioTrackInitError(errorMessage: String) = log("Playout did not start", errorMessage)

    override fun onWebRtcAudioTrackStartError(
        errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode,
        errorMessage: String,
    ) = log("Playout did not start", "$errorCode: $errorMessage")

    override fun onWebRtcAudioTrackError(errorMessage: String) = log("Playout failed", errorMessage)

    fun log(message: String, error: String) {
        AppLog.warn(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_FAILED,
            message = message,
            fields = mapOf("error" to error),
        )
    }
}
