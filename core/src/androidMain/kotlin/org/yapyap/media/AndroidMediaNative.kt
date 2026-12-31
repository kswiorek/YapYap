package org.yapyap.media

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import io.ktor.client.webrtc.*
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.ExternalAudioProcessingFactory
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoSink
import org.webrtc.audio.JavaAudioDeviceModule
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.envelopes.SourceKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.time.Duration
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * Android's media stack (docs/modules/av/design.md §8.2, §8.3): Ktor's Android engine on a PeerConnectionFactory this
 * object owns, built around a [JavaAudioDeviceModule] that records and plays out for every connection, with the
 * phone's own echo canceller and noise suppressor where it has them. libwebrtc starts recording and playout when the
 * first stream needs them.
 *
 * The outputs are the phone's communication devices (earpiece, loudspeaker, a headset, Bluetooth), switched through
 * [AudioManager] and [CallAudioRouter] while call audio is in use, and handed back to the system after; the microphone
 * follows the output (a headset's own, or the phone's) unless the phone's, the one input listed, is chosen. The call
 * audio mode, audio focus and the earpiece's proximity lock are kept here too, from the first microphone or playout
 * start to the last one, so the mode is set before the microphone opens. Cameras and the screen are
 * [AndroidVideoCapture]'s; a share goes out without sound. The library has no voice detector, so [voiceActivity] is
 * null.
 *
 * Closing this closes the engine, then disposes the factory and releases the audio module.
 */
internal class AndroidMediaNative(
    context: Context,
    private val callRouter: CallAudioRouter,
    screenAccess: ScreenCaptureAccess,
    config: MediaConfig,
) : MediaNative {
    private val context: Context = context.applicationContext
    private val audioManager: AudioManager = this.context.getSystemService(AudioManager::class.java)

    /** The output chosen for calls, null for the system's; applied while call audio is in use. */
    @Volatile
    private var playoutDevice: MediaDeviceId? = null

    private val audioLock = Any()
    private val callAudio = CallAudioTracker()
    private var closed = false

    /** The tone playing now; on the media queue only. */
    private var tone: AudioTrack? = null

    private val proximity: PowerManager.WakeLock? = context.applicationContext
        .getSystemService(PowerManager::class.java)
        .takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
        ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "YapYap:call")
        ?.apply { setReferenceCounted(false) }

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()

    private val routeListener = AudioManager.OnCommunicationDeviceChangedListener { device -> followRoute(device) }

    // Who to tell when recording fails, one per open microphone; the recording thread reads it.
    private val micsEnded = CopyOnWriteArraySet<() -> Unit>()

    private val audioModule: JavaAudioDeviceModule = run {
        initializeWebRtc(this.context)
        JavaAudioDeviceModule.builder(this.context)
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .setAudioRecordErrorCallback(RecordErrors())
            .setAudioTrackErrorCallback(TrackErrors())
            .setAudioTrackStateCallback(PlayoutRoute())
            .createAudioDeviceModule()
    }

    // Shares the camera's and the screen's textures with the encoders, and the decoders' with whoever reads them.
    private val egl: EglBase = EglBase.create()

    override val inputGain = InputGain(config)

    // Never destroyed: the library keeps one for the whole process, which the next media stack takes over, and its destroy()
    // crashes once sound has gone through it.
    private val processing = ExternalAudioProcessingFactory().apply { setCapturePostProcessing(Amplifier(inputGain)) }

    private val factory: PeerConnectionFactory = PeerConnectionFactory.builder()
        .setAudioDeviceModule(audioModule)
        .setAudioProcessingFactory(processing)
        .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, false))
        .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
        .createPeerConnectionFactory()

    private val video = AndroidVideoCapture(this.context, factory, egl, screenAccess, config.pickerTimeout)

    override val engine: WebRtcEngine = AndroidWebRtc.create {
        rtcFactory = factory
        mediaTrackFactory = NoEngineTracks
    }

    override fun devices(): Flow<List<MediaDevice>> = callbackFlow {
        // A phone's own microphone and cameras stay the same.
        val builtIn = video.cameras() +
                listOfNotNull(phoneMicrophone()?.let { MediaDevice(PHONE_MICROPHONE, MediaDeviceKind.MIC, label = "") })
        // Registering reports the devices already connected as added, so the first listing comes from it too.
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                trySend(outputs() + builtIn)
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                trySend(outputs() + builtIn)
            }
        }
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        awaitClose { audioManager.unregisterAudioDeviceCallback(callback) }
    }.distinctUntilChanged()

    override suspend fun openMic(options: AudioOptions, ended: () -> Unit): WebRtcMedia.AudioTrack {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "No permission to record audio"
        }
        synchronized(audioLock) {
            check(!closed) { "The media stack is closed" }
            if (callAudio.openMicrophone()) enterCallAudioLocked()
        }
        var source: org.webrtc.AudioSource? = null
        var track: org.webrtc.AudioTrack? = null
        try {
            // The phone's suppressor, where the module uses one; libwebrtc's own processing follows the constraints.
            audioModule.setNoiseSuppressorEnabled(options.noiseSuppression)
            val constraints = MediaConstraints().apply {
                mandatory += MediaConstraints.KeyValuePair("googEchoCancellation", options.echoCancellation.toString())
                mandatory += MediaConstraints.KeyValuePair("googNoiseSuppression", options.noiseSuppression.toString())
                mandatory += MediaConstraints.KeyValuePair("googAutoGainControl", (options.autoGain != AutoGain.OFF).toString())
                mandatory += MediaConstraints.KeyValuePair("googHighpassFilter", "true")
            }
            val createdSource = factory.createAudioSource(constraints)
            source = createdSource
            val createdTrack = factory.createAudioTrack(SourceKind.MIC.trackId, createdSource)
            track = createdTrack
            micsEnded += ended
            // Closing releases our reference to the track, then the source's; a sender still holding them keeps its own.
            return AndroidAudioTrack(createdTrack, onDispose = {
                micsEnded -= ended
                createdSource.dispose()
                microphoneStopped()
            })
        } catch (e: Throwable) {
            track?.dispose()
            source?.dispose()
            microphoneStopped()
            throw e
        }
    }

    private fun microphoneStopped() {
        synchronized(audioLock) {
            if (callAudio.closeMicrophone()) leaveCallAudioLocked()
        }
    }

    private fun enterCallAudioLocked() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.requestAudioFocus(focus)
        audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, routeListener)
        try {
            routeLocked(playoutDevice)
        } catch (e: IllegalArgumentException) {
            logAudioFailure("The chosen output is gone", e.message.orEmpty())
        } catch (e: IllegalStateException) {
            logAudioFailure("The chosen output was refused", e.message.orEmpty())
        }
        holdProximity(audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
    }

    private fun leaveCallAudioLocked() {
        audioManager.clearCommunicationDevice()
        audioManager.removeOnCommunicationDeviceChangedListener(routeListener)
        holdProximity(false)
        audioManager.abandonAudioFocusRequest(focus)
        audioManager.mode = AudioManager.MODE_NORMAL
    }

    private fun followRoute(device: AudioDeviceInfo?) {
        synchronized(audioLock) {
            if (!closed && callAudio.inCall) holdProximity(device?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
        }
    }

    /** A call has no end time to give the lock; leaving the call releases it, once the ear has moved away. */
    @SuppressLint("WakelockTimeout")
    private fun holdProximity(hold: Boolean) {
        val proximity = proximity ?: return
        if (hold && !proximity.isHeld) proximity.acquire()
        if (!hold && proximity.isHeld) proximity.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
    }

    override fun screens(): List<MediaDevice> = video.screens()

    override suspend fun openVideo(
        device: MediaDeviceId,
        format: VideoFormat,
        content: VideoContent,
        still: StillPicture,
        ended: () -> Unit,
    ): WebRtcMedia.VideoTrack = video.open(device, format, content, still, ended)

    override fun hardwareVideoCodecs(): Set<VideoCodec> =
        HardwareVideoEncoderFactory(egl.eglBaseContext, true, false).supportedCodecs.mapNotNull { info ->
            VideoCodec.entries.firstOrNull { it.name.equals(info.name, ignoreCase = true) }
        }.toSet()

    override fun audioApps(): List<AudioApp> = emptyList()

    override fun openDesktopAudio(target: DesktopAudio, ended: () -> Unit): WebRtcMedia.AudioTrack =
        throw UnsupportedOperationException("No desktop sound capture on Android")

    override fun limitedTrack(
        track: WebRtcMedia.VideoTrack,
        content: VideoContent,
        limit: VideoLimit,
    ): WebRtcMedia.VideoTrack = video.limited(track, content, limit)

    override fun addVideoSink(track: WebRtcMedia.VideoTrack, frames: (VideoFrame) -> Unit): () -> Unit {
        val native = track.getNative()
        val sink = VideoSink { frame -> frames(AndroidVideoFrame(frame)) }
        native.addSink(sink)
        return { native.removeSink(sink) }
    }

    /**
     * Records from the phone's own microphone ([PHONE_MICROPHONE]) while calls play elsewhere, or from the output's for
     * null. [active] is unused: the audio module moves a running recording and remembers the choice for the next.
     */
    @Suppress("UNUSED_PARAMETER")
    override fun setRecordingDevice(device: MediaDeviceId?, active: Boolean) {
        require(device == null || device == PHONE_MICROPHONE) { "No connected microphone $device" }
        audioModule.setPreferredInputDevice(if (device == null) null else phoneMicrophone())
    }

    private fun phoneMicrophone(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    /**
     * Plays calls on [device] (null: where Android routes them, a headset when one is connected), now in a call,
     * otherwise once one starts. A device already gone throws in a call; one gone by the time the call starts leaves it
     * on the system's route. [active] is unused: a call has call audio from its microphone or its first sound on.
     */
    @Suppress("UNUSED_PARAMETER")
    override fun setPlayoutDevice(device: MediaDeviceId?, active: Boolean) {
        playoutDevice = device
        callRouter.play(device?.let(CallOutput::of))
        synchronized(audioLock) {
            if (!closed && callAudio.inCall) routeLocked(device)
        }
    }

    /** Android moves the call by itself. */
    override val audioDeviceChanges: Flow<Unit> = emptyFlow()

    override fun followAudioDevices(recording: Boolean, playing: Boolean) = Unit

    /**
     * Routes the communication audio to [device], or hands it back to the system for null. Caller holds [audioLock].
     */
    private fun routeLocked(device: MediaDeviceId?) {
        if (device == null) {
            audioManager.clearCommunicationDevice()
            return
        }
        val chosen = audioManager.availableCommunicationDevices.firstOrNull { it.toOutput()?.id == device }
            ?: throw IllegalArgumentException("No connected speaker $device")
        check(audioManager.setCommunicationDevice(chosen)) { "Android refused to route calls to $device" }
    }

    override fun playTone(samples: ShortArray?) {
        tone?.release()
        tone = null
        if (samples == null) return
        // Played as call audio, so it follows the call's route and volume.
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(TONE_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
            .build()
        tone = track
        track.write(samples, 0, samples.size)
        track.setLoopPoints(0, samples.size, FOREVER)
        track.play()
    }

    override fun setVolume(track: WebRtcMedia.AudioTrack, volume: Double) {
        track.getNative().setVolume(volume)
    }

    override fun voiceActivity(threshold: Double, hangover: Duration): Flow<Boolean>? = null

    override fun close() {
        synchronized(audioLock) {
            closed = true
            if (callAudio.reset()) leaveCallAudioLocked()
        }
        playTone(null)
        engine.close()
        factory.dispose()
        egl.release()
        audioModule.release()
    }

    /** The outputs a call can use now, one per route and device. */
    private fun outputs(): List<MediaDevice> =
        audioManager.availableCommunicationDevices.mapNotNull { it.toOutput() }.distinctBy { it.id }

    /** Playout keeps call audio in use too: a listener without a microphone is in the call as well. */
    private inner class PlayoutRoute : JavaAudioDeviceModule.AudioTrackStateCallback {
        override fun onWebRtcAudioTrackStart() {
            synchronized(audioLock) {
                if (closed) return
                if (callAudio.startPlayout()) enterCallAudioLocked()
            }
        }

        override fun onWebRtcAudioTrackStop() {
            synchronized(audioLock) {
                if (closed) return
                if (callAudio.stopPlayout()) leaveCallAudioLocked()
            }
        }
    }

    /**
     * Recording that did not start or stopped by itself, for good: libwebrtc records again only once nothing sends the
     * microphone, so every open one ends.
     */
    private inner class RecordErrors : JavaAudioDeviceModule.AudioRecordErrorCallback {
        override fun onWebRtcAudioRecordInitError(errorMessage: String) = ended("Recording did not start", errorMessage)

        override fun onWebRtcAudioRecordStartError(
            errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
            errorMessage: String,
        ) = ended("Recording did not start", "$errorCode: $errorMessage")

        override fun onWebRtcAudioRecordError(errorMessage: String) = ended("Recording failed", errorMessage)

        private fun ended(message: String, error: String) {
            logAudioFailure(message, error)
            micsEnded.forEach { it() }
        }
    }

    /** The audio module's playout failures, logged: the call goes on unheard here. */
    private class TrackErrors : JavaAudioDeviceModule.AudioTrackErrorCallback {
        override fun onWebRtcAudioTrackInitError(errorMessage: String) =
            logAudioFailure("Playout did not start", errorMessage)

        override fun onWebRtcAudioTrackStartError(
            errorCode: JavaAudioDeviceModule.AudioTrackStartErrorCode,
            errorMessage: String,
        ) = logAudioFailure("Playout did not start", "$errorCode: $errorMessage")

        override fun onWebRtcAudioTrackError(errorMessage: String) = logAudioFailure("Playout failed", errorMessage)
    }

    private companion object {
        /** [AudioTrack.setLoopPoints] loops without end. */
        const val FOREVER = -1

        val PHONE_MICROPHONE = MediaDeviceId("mic:phone")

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
 * profile). Built-in outputs have no label; a headset is told from others by its address, or its name when it has none.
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
    val (address, label) = when (route) {
        AudioRoute.EARPIECE, AudioRoute.LOUDSPEAKER -> null to ""
        AudioRoute.HEADSET, AudioRoute.BLUETOOTH -> {
            val name = productName?.toString().orEmpty()
            address.ifBlank { name }.ifBlank { null } to name
        }
    }
    return MediaDevice(CallOutput(route, address).id, MediaDeviceKind.SPEAKER, label, route = route)
}

/** Hands the microphone's sound through [inputGain], after libwebrtc's own processing: one channel of native floats. */
private class Amplifier(inputGain: InputGain) : ExternalAudioProcessingFactory.AudioProcessing {
    private val stage = inputGain.Stage()

    override fun initialize(sampleRateHz: Int, numChannels: Int) = Unit

    override fun reset(newRate: Int) = Unit

    override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
        val samples = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        stage.process(
            frames = samples.remaining(),
            channels = 1,
            read = { frame, _ -> samples[frame] },
            write = { frame, _, sample -> samples.put(frame, sample) },
        )
    }
}

private fun logAudioFailure(message: String, error: String) {
    AppLog.warn(
        component = LogComponent.MEDIA,
        event = LogEvent.MEDIA_SOURCE_FAILED,
        message = message,
        fields = mapOf("error" to error),
    )
}
