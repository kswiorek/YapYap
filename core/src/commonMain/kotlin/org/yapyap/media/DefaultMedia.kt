package org.yapyap.media

import io.ktor.client.webrtc.WebRtcMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.launch
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.MediaRole
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.types.SenderEncoding
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * [Media] over the platform's [MediaNative], and the registry behind the ids (docs/av/design.md §8.1): every
 * native track lives here, local sources by [LocalSourceId] and received streams by [RemoteStreamId], and the
 * layers pass only the ids. Devices are listed only while someone watches them (a headless relay never touches
 * its audio system). Calls drive it through [CallMedia].
 *
 * Owns [native]: [stop] closes the local sources, then the native stack. Received tracks are the connection's: we
 * never dispose them (webrtc-java hands them out without a reference of ours, so disposing would free the
 * connection's), and closing the connection ends them without freeing them. What we own on one is its renderers:
 * the transport ends each stream here ([remoteEnded]), which removes them.
 *
 * Renderers ([showVideo]) are added and removed on the media queue, the native track keeping them unguarded; a
 * source's close and a stream's end remove theirs first, so the GUI never holds a native object.
 *
 * A received stream starts switched off and stays off until the call enables it ([setStreamEnabled]), so it never
 * plays before the call decides it should.
 *
 * Native calls (opening the microphone, close, switching devices) never run on the caller's thread: a native call
 * can block for as long as the platform's audio system does, and the caller may be the GUI's. They run in order on one
 * media coroutine, queued under the lock with the state change they follow, so they apply in the order of the
 * changes, and a device switch sees every microphone opened before it. Two flag flips run on the caller's thread
 * instead: switching off a received track as it arrives ([remoteAdded]), and turning a local source on or off
 * ([setSourceEnabled]), so mute never waits behind a slow open or device switch. An opener that stops waiting
 * (cancelled) does not leave its device open: the queue closes what it opened for nobody.
 */
@OptIn(InternalCoroutinesApi::class)
internal class DefaultMedia(
    private val native: MediaNative,
    private val scope: CoroutineScope,
    nativeContext: CoroutineContext = Dispatchers.IO,
    val config: MediaConfig = MediaConfig(),
) : Media, MediaTracks, CallMedia {
    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())

    private val nativeCalls = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val queue = scope.launch(nativeContext) {
        for (call in nativeCalls) {
            failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Native media call failed",
                    fields = mapOf("error" to e.toString()),
                )
            }) { call() }
        }
    }

    // Guards the maps, and the queueing of the native calls that follow them.
    private val lock = SynchronizedObject()
    private val locals = mutableMapOf<LocalSourceId, WebRtcMedia.Track>()
    private val remotes = mutableMapOf<RemoteStreamId, WebRtcMedia.Track>()
    private val micTests = mutableSetOf<DefaultMicTest>()
    private val videoSources = mutableMapOf<LocalSourceId, VideoSource>()
    private val hardware: Set<VideoCodec> by lazy { native.hardwareVideoCodecs() }
    private var videoSettings = VideoSettings()
    private val renderers = mutableMapOf<WebRtcMedia.Track, MutableSet<Renderer>>()
    private var closed = false

    /**
     * Takes [track] in as a local source; it must be built on [native]'s factory. Closing the source closes the
     * track.
     */
    fun addLocal(track: WebRtcMedia.Track): LocalSourceId {
        val id = LocalSourceId(Uuid.random())
        synchronized(lock) { locals[id] = track }
        return id
    }

    /** Takes a video [track] in as a local source, remembering its role and [format] for [encoding]. */
    private fun addVideo(track: WebRtcMedia.VideoTrack, format: VideoFormat): LocalSourceId {
        val id = addLocal(track)
        val role = MediaRole.ofTrackId(track.id) ?: return id
        synchronized(lock) { videoSources[id] = VideoSource(role, format) }
        return id
    }

    /** The received track behind [stream]; null once it ended. */
    fun remoteTrack(stream: RemoteStreamId): WebRtcMedia.Track? = synchronized(lock) { remotes[stream] }

    override suspend fun openMic(options: AudioOptions): LocalSourceId? {
        val id = onQueue(failed = null, abandon = { it?.let(::closeSource) }) {
            failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Microphone could not be opened",
                    fields = mapOf("error" to e.toString()),
                )
                null
            }) { addLocal(native.openMic(options)) }
        } ?: return null
        AppLog.info(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_OPENED,
            message = "Microphone opened",
            fields = mapOf("source" to id.value),
        )
        return id
    }

    override suspend fun open(device: MediaDeviceId, format: VideoFormat): OpenResult {
        val abandon = { result: OpenResult -> if (result is OpenResult.Opened) closeSource(result.source) }
        val result = onQueue(failed = OpenResult.Failed, abandon = abandon) {
            failingAs({ e ->
                if (e is MediaDeviceGoneException) {
                    OpenResult.DeviceGone
                } else if (e is ScreenPickCancelledException) {
                    OpenResult.Cancelled
                } else {
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Video source could not be opened",
                        fields = mapOf("device" to device.value, "error" to e.toString()),
                    )
                    OpenResult.Failed
                }
            }) { OpenResult.Opened(addVideo(native.openVideo(device, format), format)) }
        }
        if (result is OpenResult.Opened) {
            AppLog.info(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_OPENED,
                message = "Video source opened",
                fields = mapOf("source" to result.source.value),
            )
        }
        return result
    }

    override suspend fun listScreens(): List<MediaDevice> = onQueue(failed = emptyList()) {
        failingAs({ e ->
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "Screens could not be listed",
                fields = mapOf("error" to e.toString()),
            )
            emptyList()
        }) { native.screens() }
    }

    override suspend fun listAudioApps(): List<AudioApp> = onQueue(failed = emptyList()) {
        failingAs({ e ->
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "Audio apps could not be listed",
                fields = mapOf("error" to e.toString()),
            )
            emptyList()
        }) { native.audioApps() }
    }

    override suspend fun openDesktopAudio(target: DesktopAudio): OpenResult {
        val abandon = { result: OpenResult -> if (result is OpenResult.Opened) closeSource(result.source) }
        val result = onQueue(failed = OpenResult.Failed, abandon = abandon) {
            failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Desktop sound could not be captured",
                    fields = mapOf("error" to e.toString()),
                )
                OpenResult.Failed
            }) { OpenResult.Opened(addLocal(native.openDesktopAudio(target))) }
        }
        if (result is OpenResult.Opened) {
            AppLog.info(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_OPENED,
                message = "Desktop sound opened",
                fields = mapOf("source" to result.source.value),
            )
        }
        return result
    }

    override fun showVideo(source: LocalSourceId, frames: (VideoFrame) -> Unit): VideoSubscription? =
        synchronized(lock) { locals[source]?.let { render(it, frames) } }

    override fun showVideo(stream: RemoteStreamId, frames: (VideoFrame) -> Unit): VideoSubscription? =
        synchronized(lock) { remotes[stream]?.let { render(it, frames) } }

    override fun close(source: LocalSourceId) = closeSource(source)

    override fun setSourceEnabled(source: LocalSourceId, enabled: Boolean) {
        // Not behind the queue, so mute applies at once. Safe under the lock: a source leaves [locals] before its close
        // is queued, so a track found here is not closed yet. Every enable of a local source comes this way, so no
        // queued one can undo a later one.
        synchronized(lock) {
            val track = locals[source] ?: return
            failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Source could not be switched",
                    fields = mapOf("source" to source.value, "error" to e.toString()),
                )
            }) { track.enable(enabled) }
        }
    }

    override fun isOpen(source: LocalSourceId): Boolean = synchronized(lock) { source in locals }

    override fun closeSource(source: LocalSourceId) {
        synchronized(lock) {
            val track = locals.remove(source) ?: return
            videoSources.remove(source)
            removeRenderers(track)
            later { track.close() }
        }
    }

    override fun hardwareVideoCodecs(): Set<VideoCodec> = hardware

    override fun setVideoSettings(settings: VideoSettings) {
        synchronized(lock) { videoSettings = settings }
    }

    override fun encoding(source: LocalSourceId): SenderEncoding? {
        val (video, settings) = synchronized(lock) { videoSources[source] to videoSettings }
        video ?: return null
        return senderEncoding(video.role, video.format, settings, hardware)
    }

    override fun setStreamEnabled(stream: RemoteStreamId, enabled: Boolean) {
        synchronized(lock) { remotes[stream]?.let { track -> later { track.enable(enabled) } } }
    }

    override fun setStreamVolume(stream: RemoteStreamId, volume: Double) {
        synchronized(lock) {
            val track = remotes[stream] as? WebRtcMedia.AudioTrack ?: return
            later { native.setVolume(track, volume) }
        }
    }

    override fun setCaptureDevice(device: MediaDeviceId?) {
        later {
            // Only microphones record through the audio module; desktop sound is our own capture.
            val active = synchronized(lock) { locals.values.any { it.id == MediaRole.MIC.trackId } }
            native.setRecordingDevice(device, active)
        }
    }

    override suspend fun setPlayoutDevice(device: MediaDeviceId?) {
        later {
            val active = synchronized(lock) { remotes.values.any { it.kind == WebRtcMedia.TrackType.AUDIO } }
            native.setPlayoutDevice(device, active)
        }
    }

    override fun voiceActivity(threshold: Double?): Flow<Boolean> =
        native.voiceActivity(threshold ?: config.voiceActivityThreshold, config.voiceActivityHangover)

    /**
     * Opens a microphone and loops it back (DefaultMicTest). The loop is built on the media queue, like every native
     * call, so [stop] never disposes the engine under it; a test [stop] will not end is released there and then.
     */
    override suspend fun micTest(audio: AudioOptions, gate: VoiceGate): MicTest? {
        val source = openMic(audio) ?: return null
        val test = onQueue(failed = null, abandon = { it?.let(::endMicTest) }) {
            val track = local(source) ?: return@onQueue null
            val connected = failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Mic test could not start",
                    fields = mapOf("error" to e.toString()),
                )
                null
            }) { DefaultMicTest.connect(this, native.engine, source, track, gate, scope) } ?: return@onQueue null
            val kept = synchronized(lock) { !closed && micTests.add(connected) }
            if (kept) connected else null.also { connected.release() }
        }
        // Without a test, the microphone goes (a released test took it already).
        if (test == null) closeSource(source)
        return test
    }

    /** Takes [source] out of the books without closing it; for a caller already on the native queue. */
    fun takeLocal(source: LocalSourceId): WebRtcMedia.Track? = synchronized(lock) { locals.remove(source) }

    /** Ends [test], once: whoever takes it out of the books (its close, or [stop]) frees it. */
    fun endMicTest(test: DefaultMicTest) {
        synchronized(lock) { if (micTests.remove(test)) later { test.release() } }
    }

    override fun local(source: LocalSourceId): WebRtcMedia.Track? = synchronized(lock) { locals[source] }

    override fun remoteAdded(track: WebRtcMedia.Track): RemoteStreamId {
        // Off at once, not behind the queue: nothing else holds the new track yet, and it must not play before the
        // call decides. The connection's track collector calls this, never the GUI.
        track.enable(false)
        val id = RemoteStreamId(Uuid.random())
        synchronized(lock) { remotes[id] = track }
        return id
    }

    override fun remoteEnded(stream: RemoteStreamId) {
        synchronized(lock) { remotes.remove(stream)?.let(::removeRenderers) }
    }

    /** Adds a renderer of [track]'s frames on the queue; under [lock], with [track] in the books. */
    private fun render(track: WebRtcMedia.Track, frames: (VideoFrame) -> Unit): VideoSubscription? {
        val video = track as? WebRtcMedia.VideoTrack ?: return null
        if (track.kind != WebRtcMedia.TrackType.VIDEO) return null
        if (closed) return null
        val renderer = Renderer(video, frames)
        if (!later { renderer.add() }) return null
        renderers.getOrPut(track) { mutableSetOf() } += renderer
        return object : VideoSubscription {
            override fun close() = synchronized(lock) {
                val shown = renderers[track] ?: return@synchronized
                if (shown.remove(renderer)) {
                    if (shown.isEmpty()) renderers.remove(track)
                    later { renderer.remove() }
                }
            }
        }
    }

    /** Queues the removal of every renderer of [track], under [lock], before whatever ends it is queued. */
    private fun removeRenderers(track: WebRtcMedia.Track) {
        renderers.remove(track)?.forEach { renderer -> later { renderer.remove() } }
    }

    /** One renderer on a native track; [add] and [remove] run only on the media queue, in that order. */
    private inner class Renderer(private val track: WebRtcMedia.VideoTrack, private val frames: (VideoFrame) -> Unit) {
        private var stop: (() -> Unit)? = null

        fun add() {
            stop = native.addVideoSink(track, frames)
        }

        fun remove() {
            stop?.invoke()
            stop = null
        }
    }

    /**
     * Queues a native call, called under [lock] where it follows a state change so calls keep the order of the
     * changes; false once media is closed.
     */
    private fun later(call: suspend () -> Unit): Boolean = nativeCalls.trySend(call).isSuccess

    /**
     * Runs [call] on the media queue and returns its result; [failed] once media is closed. A result its caller
     * stopped waiting for (cancelled) goes to [abandon], so a device opened for nobody does not stay open.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> onQueue(failed: T, abandon: (T) -> Unit = {}, call: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        val queued = later {
            val value = try {
                call()
            } catch (e: Throwable) {
                result.completeExceptionally(e)
                throw e
            }
            if (!result.complete(value)) abandon(value)
        }
        if (!queued) return failed
        return try {
            result.await()
        } catch (e: CancellationException) {
            // Either the queue sees us gone and abandons its result, or it had finished and we abandon it here.
            if (!result.completeExceptionally(e)) abandon(result.getCompleted())
            throw e
        }
    }

    /**
     * Ends the mic tests, closes the local sources and the native stack, at node stop: the native calls already
     * queued run first, so none meets a disposed engine.
     */
    suspend fun stop() {
        val tests = synchronized(lock) {
            closed = true
            renderers.keys.toList().forEach(::removeRenderers)
            micTests.toList().also { micTests.clear() }
        }
        tests.forEach { test -> later { test.release() } }
        nativeCalls.close()
        queue.join()
        val open = synchronized(lock) {
            videoSources.clear()
            locals.values.toList().also { locals.clear() }
        }
        open.forEach { it.close() }
        native.close()
    }
}

/** A local video source's role and the format it is captured at. */
private class VideoSource(val role: MediaRole, val format: VideoFormat)

/**
 * Runs [block], a failure of it becoming [failed]'s value: an exception, or the native library's own failure (a plain
 * [Error], as webrtc-java throws when a busy camera will not start), which would otherwise escape the media queue and
 * end it. Cancellation and every other error pass.
 */
internal inline fun <T> failingAs(failed: (Throwable) -> T, block: () -> T): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        if (e !is Exception && e::class != Error::class) throw e
        failed(e)
    }
