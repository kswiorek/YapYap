package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.audio.CustomAudioSource
import dev.onvoid.webrtc.media.video.CustomVideoSource
import dev.onvoid.webrtc.media.video.NativeI420Buffer
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.testfixtures.NoOfferedIceServers
import org.yapyap.transport.webrtc.backend.DefaultWebRtcBackend
import org.yapyap.transport.webrtc.backend.WebRtcBackendConfig
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.transport.DefaultWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import dev.onvoid.webrtc.media.video.VideoFrame as NativeFrame

internal val alicePeer = PeerId("a".repeat(64))
internal val bobPeer = PeerId("b".repeat(64))
internal val carolPeer = PeerId("c".repeat(64))

internal const val MIC_TRACK_ID = "mic"

internal const val FRAME_WIDTH = 320
internal const val FRAME_HEIGHT = 180

/**
 * One side of a call: its own native stack, media service, backend and transport. [tracks] is what the backend is
 * given in place of the media service; [withSound] puts it on the computer's own sound devices.
 */
internal class MediaPeer(
    val id: PeerId,
    scope: CoroutineScope,
    withSound: Boolean,
    tracks: (DefaultMedia) -> MediaTracks,
) {
    val native = JvmMediaNative(JvmMediaNative.audioModule(withSound), MediaConfig())
    val media = DefaultMedia(native, scope)
    val backend = DefaultWebRtcBackend(
        MutableStateFlow(WebRtcBackendConfig()),
        native.engine,
        networkMonitor = null,
        mediaTracks = tracks(media),
        iceServerSource = NoOfferedIceServers,
    )
    val transport = DefaultWebRtcTransport(backend)

    /** This side's remote stream events, in order, for a test to take one at a time. */
    val events = Channel<WebRtcRemoteStreamEvent>(Channel.UNLIMITED)
}

/**
 * Real WebRTC peers in one process, without a sound card unless a peer asks for it, signaling each other in memory. Built by [mediaCallTest],
 * which closes the peers and whatever [closeAfterPeers] registered.
 */
internal class MediaCall(val scope: CoroutineScope) {
    private val peers = mutableListOf<MediaPeer>()
    private val jobs = mutableListOf<Job>()
    private val beforeClose = mutableListOf<suspend () -> Unit>()
    private val afterClose = mutableListOf<() -> Unit>()

    /** What happens to a signal a peer sends; a test replaces it to hold one back. */
    var route: suspend (WebRtcSignal) -> Unit = ::deliver

    suspend fun peer(
        id: PeerId,
        withSound: Boolean = false,
        tracks: (DefaultMedia) -> MediaTracks = { it },
    ): MediaPeer {
        val peer = MediaPeer(id, scope, withSound, tracks)
        peers += peer
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            peer.backend.remoteStreamEvents.collect { peer.events.send(it) }
        }
        peer.transport.start(id)
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            peer.transport.outgoingSignals.map { it.signal }.collect { route(it) }
        }
        return peer
    }

    suspend fun deliver(signal: WebRtcSignal) = peers.first { it.id == signal.target }.transport.handleSignal(signal)

    suspend fun connect(from: MediaPeer, to: MediaPeer) {
        from.transport.openSession(to.id)
        from.transport.sessionStates.first { it[to.id]?.phase == WebRtcSessionPhase.CONNECTED }
        to.transport.sessionStates.first { it[from.id]?.phase == WebRtcSessionPhase.CONNECTED }
    }

    /** A synthetic microphone on [peer]'s stack. Its track does not own the source. */
    fun mic(peer: MediaPeer): SyntheticMic = SyntheticMic(peer.native.factory).also { mic ->
        beforeClose += { mic.stopPushing() }
        closeAfterPeers { mic.dispose() }
    }

    /** A synthetic camera or screen on [peer]'s stack. Its track does not own the source. */
    fun camera(peer: MediaPeer, role: SourceKind = SourceKind.CAMERA): SyntheticCamera =
        SyntheticCamera(peer.native.factory, role).also { camera ->
            beforeClose += { camera.stopPushing() }
            closeAfterPeers { camera.dispose() }
        }

    /** Runs [stop] while the peers are still up, for whatever feeds their sources. */
    fun stopBeforePeersClose(stop: suspend () -> Unit) {
        beforeClose += stop
    }

    fun closeAfterPeers(close: () -> Unit) {
        afterClose += close
    }

    suspend fun close() {
        beforeClose.forEach { it() }
        jobs.forEach { it.cancelAndJoin() }
        for (peer in peers) {
            runCatching { peer.transport.stop() }
            peer.media.stop()
        }
        afterClose.forEach { it() }
        scope.cancel()
    }
}

internal fun mediaCallTest(timeout: Duration = 60.seconds, block: suspend MediaCall.() -> Unit) = runBlocking<Unit> {
    withTimeout(timeout) {
        val call = MediaCall(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        try {
            call.block()
        } finally {
            withContext(NonCancellable) { call.close() }
        }
    }
}

/**
 * A synthetic microphone: a custom audio source carrying a continuous 440 Hz tone. Pushing starts only once the
 * receiver has the stream (or the track is in the loopback call): pushing before the track carries crashed the JVM
 * natively. [sourceGoesWithTrack] disposes the source when the track is closed.
 */
internal class SyntheticMic(
    factory: PeerConnectionFactory,
    sourceGoesWithTrack: Boolean = false,
    trackId: String = MIC_TRACK_ID,
) {
    private val source = CustomAudioSource()
    val track = JvmAudioTrack(
        factory.createAudioTrack(trackId, source),
        onDispose = { if (sourceGoesWithTrack) source.dispose() },
    )
    private var pusher: Job? = null

    fun startPushing(scope: CoroutineScope) {
        pusher = scope.launch {
            val buffer = ByteArray(FRAMES_PER_BUFFER * 2)
            val amplitude = 0.3 * Short.MAX_VALUE
            var frame = 0L
            while (isActive) {
                for (i in 0 until FRAMES_PER_BUFFER) {
                    val sample = (sin(2 * PI * TONE_HZ * frame / SAMPLE_RATE) * amplitude).toInt()
                    buffer[2 * i] = sample.toByte()
                    buffer[2 * i + 1] = (sample shr 8).toByte()
                    frame++
                }
                source.pushAudio(buffer, 16, SAMPLE_RATE, 1, FRAMES_PER_BUFFER)
                delay(10.milliseconds)
            }
        }
    }

    suspend fun stopPushing() {
        pusher?.cancelAndJoin()
        pusher = null
    }

    fun dispose() = source.dispose()

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val FRAMES_PER_BUFFER = 480
        const val TONE_HZ = 440.0
    }
}

/**
 * A synthetic camera or screen: a custom video source with moving frames pushed while [startPushing] runs. Pushing starts only
 * once the receiver has the stream, as the audio test does: pushing before the track carries crashed the JVM.
 * [sourceGoesWithTrack] disposes the native track and the source when the track is closed; stop pushing before that.
 */
internal class SyntheticCamera(
    factory: PeerConnectionFactory,
    role: SourceKind,
    sourceGoesWithTrack: Boolean = false,
) {
    private val source = CustomVideoSource()
    val nativeTrack = factory.createVideoTrack(role.trackId, source)
    val track = JvmVideoTrack(nativeTrack, onDispose = { if (sourceGoesWithTrack) disposeWithTrack() })

    /** Set to push the same picture over and over. */
    @Volatile
    var still = false
    private var pusher: Job? = null

    fun startPushing(scope: CoroutineScope, interval: Duration = 33.milliseconds) {
        pusher = scope.launch {
            var frameNumber = 0
            while (isActive) {
                val buffer = NativeI420Buffer.allocate(FRAME_WIDTH, FRAME_HEIGHT)
                fillMovingGradient(buffer, if (still) frameNumber else ++frameNumber)
                val frame = NativeFrame(buffer, System.nanoTime())
                source.pushFrame(frame)
                frame.release()
                delay(interval)
            }
        }
    }

    suspend fun stopPushing() {
        pusher?.cancelAndJoin()
        pusher = null
    }

    private fun disposeWithTrack() {
        nativeTrack.dispose()
        source.dispose()
    }

    /** Disposes the source only, as the audio test does: disposing the track while a native sender may still hold it fails. */
    fun dispose() = source.dispose()
}

/** Luma is a gradient shifted by [frame], chroma is neutral grey: content changes every frame. */
private fun fillMovingGradient(buffer: NativeI420Buffer, frame: Int) {
    val luma = buffer.dataY
    for (row in 0 until buffer.height) {
        for (column in 0 until buffer.width) {
            luma.put(row * buffer.strideY + column, (row + column + frame).toByte())
        }
    }
    val chromaU = buffer.dataU
    for (i in 0 until chromaU.capacity()) chromaU.put(i, 128.toByte())
    val chromaV = buffer.dataV
    for (i in 0 until chromaV.capacity()) chromaV.put(i, 128.toByte())
}

/** Polls [check] every 100 ms, for native state that reports no change; fails with [what] after [timeout]. */
internal suspend fun awaitUntil(what: String, timeout: Duration = 30.seconds, check: suspend () -> Boolean) {
    val settled = withTimeoutOrNull(timeout) {
        while (!check()) delay(100.milliseconds)
        true
    }
    assertTrue(settled == true, "timed out waiting for: $what")
}
