package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.VideoLimit
import org.yapyap.transport.webrtc.port.MediaTracks
import org.yapyap.transport.webrtc.types.SenderEncoding
import org.yapyap.transport.webrtc.types.VoiceLimit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/**
 * [Media] over the platform's [MediaNative], and the registry behind the ids (docs/modules/av/design.md §8.1): every
 * native track lives here, local sources by [LocalSourceId] and received streams by [RemoteStreamId], and the
 * layers pass only the ids. Devices are listed only while someone watches them (a headless relay never touches
 * its audio system). Calls drive it through [CallMedia].
 *
 * Owns [native]: [stop] closes the local sources, then the native stack. Received tracks are the connection's: we
 * never dispose them (webrtc-java hands them out without a reference of ours, so disposing would free the
 * connection's), and closing the connection ends them without freeing them. What we own on one is its renderers:
 * the transport ends each stream here ([remoteEnded]), which removes them.
 *
 * A shared screen that stands still is hardly sent, or not at all ([StillPicture]), until a connection that has nothing
 * of it takes it ([attached]); a renderer that starts meanwhile gets a copy of it ([KeptPicture]).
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
 * changes, and a device switch sees every microphone opened before it. Mute ([setSourceEnabled]) is queued too:
 * a native call can wait on the platform's audio system for good, and mute is called from the GUI. One flag flip runs
 * on the caller's thread instead: switching off a received track as it arrives ([remoteAdded]), on the connection's
 * collector. An opener that stops waiting (cancelled) does not leave its device open: the queue closes what it opened
 * for nobody.
 *
 * A watchdog times the queue's calls: one still running after [MediaConfig.nativeCallStall] makes media [stalled],
 * and [stop] then leaves the native stack as it is instead of waiting on it for good.
 */
@OptIn(InternalCoroutinesApi::class)
internal class DefaultMedia(
    private val native: MediaNative,
    private val scope: CoroutineScope,
    nativeContext: CoroutineContext = Dispatchers.IO,
    val config: MediaConfig = MediaConfig(),
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : Media, MediaTracks, CallMedia {
    /** The WebRTC engine of this media stack, which the node's WebRTC backend borrows. */
    val engine: WebRtcEngine get() = native.engine

    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())

    private val nativeCalls = Channel<QueuedCall>(Channel.UNLIMITED)

    // The queue's running call, a new value per call so the watchdog times each one afresh; null while idle.
    private val running = MutableStateFlow<RunningCall?>(null)
    private val stalledFlow = MutableStateFlow(false)
    override val stalled: StateFlow<Boolean> = stalledFlow.asStateFlow()

    private val queue = scope.launch(nativeContext) {
        var started = 0L
        for ((limit, call) in nativeCalls) {
            running.value = RunningCall(++started, limit)
            try {
                failingAs({ e ->
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Native media call failed",
                        fields = mapOf("error" to e.toString()),
                    )
                }) { call() }
            } finally {
                running.value = null
            }
        }
    }

    private val watchdog = scope.launch {
        running.collectLatest { call ->
            stalledFlow.value = false
            call ?: return@collectLatest
            delay(call.limit)
            stalledFlow.value = true
            AppLog.error(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_NATIVE_STALLED,
                message = "A native media call has not returned; media is stuck until restart",
                fields = mapOf("after" to call.limit.toString()),
            )
        }
    }

    // Guards the maps, and the queueing of the native calls that follow them.
    private val lock = SynchronizedObject()
    private val locals = mutableMapOf<LocalSourceId, WebRtcMedia.Track>()
    private val remotes = mutableMapOf<RemoteStreamId, WebRtcMedia.Track>()
    private val micTests = mutableSetOf<DefaultMicTest>()
    private val videoSources = mutableMapOf<LocalSourceId, VideoSource>()

    // The sources that are another one held to a limit, also in [locals] once open; they end with it.
    private val limitedSources = mutableMapOf<LocalSourceId, LimitedSource>()
    private val hardware: Set<VideoCodec> by lazy { native.hardwareVideoCodecs() }
    private var videoSettings = VideoSettings()
    private val limitedOpenedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val limitedOpened: Flow<Unit> = limitedOpenedFlow.asSharedFlow()
    private val uploadBudgetFlow = MutableStateFlow<Int?>(null)
    override val uploadBudget: StateFlow<Int?> = uploadBudgetFlow.asStateFlow()
    private val voiceLimitFlow = MutableStateFlow<VoiceLimit?>(null)
    override val voiceLimit: StateFlow<VoiceLimit?> = voiceLimitFlow.asStateFlow()
    private val sourceEnded = MutableSharedFlow<LocalSourceId>()
    override val endedSources: Flow<LocalSourceId> = sourceEnded.asSharedFlow()
    private val renderers = mutableMapOf<WebRtcMedia.Track, MutableSet<Renderer>>()

    // What each shared screen shows, ours and received; one of its [renderers] fills it.
    private val keptPictures = mutableMapOf<WebRtcMedia.Track, KeptPicture>()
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

    /**
     * Takes a video [track] in as a local source, remembering its role, [format] and [content] for [encoding]. [still] is
     * what its capture holds frames back by.
     */
    fun addVideo(
        track: WebRtcMedia.VideoTrack,
        format: VideoFormat,
        content: VideoContent,
        still: StillPicture = stillPicture(content),
    ): LocalSourceId {
        val id = addLocal(track)
        val role = SourceKind.ofTrackId(track.id) ?: return id
        synchronized(lock) {
            videoSources[id] = VideoSource(role, format, content, still)
            if (role == SourceKind.SCREEN) keepPicture(track)
        }
        return id
    }

    /** Repeating a `DETAIL` share's picture saves nothing: libwebrtc pads it for 2 s after every frame. */
    private fun stillPicture(content: VideoContent) = StillPicture(
        wait = config.stillPictureWait,
        repeat = config.stillPictureRepeat.takeIf { content == VideoContent.MOTION },
        offerAgain = config.stillPictureOfferAgain,
        timeSource = timeSource,
    )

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
            }) { openEnding(::addLocal) { ended -> native.openMic(options, ended) } }
        } ?: return null
        AppLog.info(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_OPENED,
            message = "Microphone opened",
            fields = mapOf("source" to id.value),
        )
        return id
    }

    override suspend fun open(device: MediaDeviceId, format: VideoFormat, content: VideoContent): OpenResult {
        val notPicked = failingAs({ e -> notOpened(device, e) }) {
            native.awaitPick(device)
            null
        }
        if (notPicked != null) return notPicked
        val abandon = { result: OpenResult -> if (result is OpenResult.Opened) closeSource(result.source) }
        // A screen may wait for the platform's picker first.
        val limit = config.pickerTimeout + config.nativeCallStall
        val result = onQueue(failed = OpenResult.Failed, abandon = abandon, limit = limit) {
            failingAs({ e -> notOpened(device, e) }) {
                val still = stillPicture(content)
                val source = openEnding({ track -> addVideo(track, format, content, still) }) { ended ->
                    native.openVideo(device, format, content, still, ended)
                }
                OpenResult.Opened(source)
            }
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

    /** What [open] answers when [device] did not open because of [error]. */
    private fun notOpened(device: MediaDeviceId, error: Throwable): OpenResult = when (error) {
        is MediaDeviceGoneException -> OpenResult.DeviceGone
        is ScreenPickCancelledException -> OpenResult.Cancelled
        else -> {
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "Video source could not be opened",
                fields = mapOf("device" to device.value, "error" to error.toString()),
            )
            OpenResult.Failed
        }
    }

    /**
     * Runs [open] on the media queue and takes its track in with [add]; a capture the system ends closes its source,
     * after the opening at the soonest and only if it is still open.
     */
    private suspend fun <T : WebRtcMedia.Track> openEnding(
        add: (T) -> LocalSourceId,
        open: suspend (ended: () -> Unit) -> T,
    ): LocalSourceId {
        val opened = CompletableDeferred<LocalSourceId>()
        val track = open {
            scope.launch {
                val source = opened.await()
                if (!dropLocal(source)) return@launch
                AppLog.info(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_CLOSED,
                    message = "The system ended a source",
                    fields = mapOf("source" to source.value),
                )
                sourceEnded.emit(source)
            }
        }
        return add(track).also { opened.complete(it) }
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
        // macOS holds the first capture until the user has answered whether it may record the system's audio.
        val limit = config.pickerTimeout + config.nativeCallStall
        val result = onQueue(failed = OpenResult.Failed, abandon = abandon, limit = limit) {
            failingAs({ e ->
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Desktop sound could not be captured",
                    fields = mapOf("error" to e.toString()),
                )
                OpenResult.Failed
            }) {
                OpenResult.Opened(openEnding(::addLocal) { ended -> native.openDesktopAudio(target, ended) })
            }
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
        // Queued under the lock: a source leaves [locals] before its close is queued, so the switch runs before it.
        synchronized(lock) {
            val track = locals[source] ?: return
            later {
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
    }

    override fun isOpen(source: LocalSourceId): Boolean = synchronized(lock) { source in locals }

    override fun closeSource(source: LocalSourceId) {
        dropLocal(source)
    }

    /** False when [source] was closed before. */
    private fun dropLocal(source: LocalSourceId): Boolean = synchronized(lock) {
        val track = locals.remove(source) ?: return false
        videoSources.remove(source)
        // Before the source: their tracks take its frames.
        limitedSources.filterValues { it.source == source }.keys.forEach(::dropLimited)
        removeRenderers(track)
        later { track.close() }
        true
    }

    override fun hardwareVideoCodecs(): Set<VideoCodec> = hardware

    override fun setVideoSettings(settings: VideoSettings) {
        synchronized(lock) {
            videoSettings = settings
            uploadBudgetFlow.value = settings.uploadBudget?.toIntBps()
        }
    }

    override fun setVoiceLimit(limit: Bitrate?) {
        voiceLimitFlow.value = limit?.let {
            VoiceLimit(it.toIntBps().coerceIn(VoiceLimit.OPUS_BITRATES), config.limitedVoicePacket)
        }
    }

    override fun attached(source: LocalSourceId) {
        synchronized(lock) { videoSources[limitedSources[source]?.source ?: source] }?.still?.sendAgain()
    }

    override fun limited(source: LocalSourceId, limits: Set<VideoLimit>): Map<VideoLimit, LocalSourceId> =
        synchronized(lock) {
            val track = locals[source] ?: return emptyMap()
            val video = videoSources[source]
            if (video == null || track !is WebRtcMedia.VideoTrack) return limits.associateWith { source }
            val effective = limits.associateWith { effectiveLimit(video.role, video.format, it) }
            val needed = effective.values.toSet() - VideoLimit.NONE
            val known = limitedSources.filterValues { it.source == source }
            known.filterValues { it.limit !in needed }.keys.forEach(::dropLimited)
            for (limit in needed - known.values.map { it.limit }.toSet()) {
                val id = LocalSourceId(Uuid.random())
                limitedSources[id] = LimitedSource(source, limit)
                later { openLimited(id, track, video.content, limit) }
            }
            val open = known.filterKeys { it in locals && it in limitedSources }.entries
                .associate { (id, limited) -> limited.limit to id } + (VideoLimit.NONE to source)
            effective.mapNotNull { (limit, held) -> open[held]?.let { limit to it } }.toMap()
        }

    /** Opens the track of the limited source [id], unless it was dropped while it waited; on the media queue. */
    private fun openLimited(id: LocalSourceId, track: WebRtcMedia.VideoTrack, content: VideoContent, limit: VideoLimit) {
        if (synchronized(lock) { id !in limitedSources }) return
        val opened = failingAs({ e ->
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "A limited video source could not be opened",
                fields = mapOf("source" to id.value, "error" to e.toString()),
            )
            null
        }) { native.limitedTrack(track, content, limit) }
        val wanted = synchronized(lock) {
            if (opened == null) limitedSources.remove(id)
            (opened != null && id in limitedSources).also { if (it) locals[id] = checkNotNull(opened) }
        }
        if (wanted) limitedOpenedFlow.tryEmit(Unit) else opened?.close()
    }

    /** Ends the limited source [id], under [lock]; one still opening closes itself. */
    private fun dropLimited(id: LocalSourceId) {
        limitedSources.remove(id)
        locals.remove(id)?.let { track -> later { track.close() } }
    }

    override fun encoding(source: LocalSourceId): SenderEncoding? {
        val limited: LimitedSource?
        val video: VideoSource?
        val settings: VideoSettings
        synchronized(lock) {
            limited = limitedSources[source]
            video = videoSources[limited?.source ?: source]
            settings = videoSettings
        }
        video ?: return null
        return senderEncoding(video.role, video.format, video.content, settings, hardware, limited?.limit ?: VideoLimit.NONE)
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
            val active = synchronized(lock) { locals.values.any { it.id == SourceKind.MIC.trackId } }
            native.setRecordingDevice(device, active)
        }
    }

    override fun setPlayoutDevice(device: MediaDeviceId?) {
        later {
            val active = synchronized(lock) { remotes.values.any { it.kind == WebRtcMedia.TrackType.AUDIO } }
            native.setPlayoutDevice(device, active)
        }
    }

    override fun setDialingTone(on: Boolean) {
        later { native.playTone(if (on) dialingTone() else null) }
    }

    override fun speech(gate: VoiceGate.VoiceActivity, levels: Flow<Double>): Flow<Boolean> {
        val hangover = config.voiceActivityHangover
        // The detector reports only changes, from its first speech on: silent until then. Without a detector the voice
        // check passes, so it never keeps the microphone shut.
        val voice = if (gate.voice) {
            native.voiceActivity(config.voiceActivityThreshold, hangover)?.onStart { emit(false) } ?: flowOf(true)
        } else {
            flowOf(true)
        }
        val loud = gate.loudness?.takeIf { it > 0.0 }
            ?.let { threshold -> loudnessSpeech(levels, threshold, hangover, timeSource) }
            ?: flowOf(true)
        return combine(voice, loud) { speaking, loudEnough -> speaking && loudEnough }.distinctUntilChanged()
    }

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
            if (!kept) {
                connected.release()
                return@onQueue null
            }
            connected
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

    override fun remoteAdded(track: WebRtcMedia.Track, senderTrack: String): RemoteStreamId {
        // Off at once, not behind the queue: nothing else holds the new track yet, and it must not play before the
        // call decides. The connection's track collector calls this, never the GUI.
        track.enable(false)
        val id = RemoteStreamId(Uuid.random())
        synchronized(lock) {
            remotes[id] = track
            if (track is WebRtcMedia.VideoTrack && senderTrack == SourceKind.SCREEN.trackId) keepPicture(track)
        }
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
        val renderer = Renderer(video, frames, keptPictures[track])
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

    /** Keeps what the shared screen [track] shows, for as long as it is in the books; under [lock]. */
    private fun keepPicture(track: WebRtcMedia.VideoTrack) {
        val picture = KeptPicture(config.keptPictureInterval, timeSource)
        val renderer = Renderer(track, picture::offer, kept = null)
        if (!later { renderer.add() }) return
        keptPictures[track] = picture
        renderers.getOrPut(track) { mutableSetOf() } += renderer
    }

    /** Queues the removal of every renderer of [track], under [lock], before whatever ends it is queued. */
    private fun removeRenderers(track: WebRtcMedia.Track) {
        keptPictures.remove(track)
        renderers.remove(track)?.forEach { renderer -> later { renderer.remove() } }
    }

    /**
     * One renderer on a native track, which starts with the [kept] picture, if any; [add] and [remove] run only on the
     * media queue, in that order.
     */
    private inner class Renderer(
        private val track: WebRtcMedia.VideoTrack,
        private val frames: (VideoFrame) -> Unit,
        private val kept: KeptPicture?,
    ) {
        private var stop: (() -> Unit)? = null

        fun add() {
            kept?.show(frames)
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
    private fun later(limit: Duration = config.nativeCallStall, call: suspend () -> Unit): Boolean =
        nativeCalls.trySend(QueuedCall(limit, call)).isSuccess

    /**
     * Runs [call] on the media queue and returns its result; [failed] once media is closed. A result its caller
     * stopped waiting for (cancelled) goes to [abandon], so a device opened for nobody does not stay open.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> onQueue(
        failed: T,
        abandon: (T) -> Unit = {},
        limit: Duration = config.nativeCallStall,
        call: suspend () -> T,
    ): T {
        val result = CompletableDeferred<T>()
        val queued = later(limit) {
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
     * queued run first, so none meets a disposed engine. When media stalled, the queue never drains: the sources and
     * the native stack are left as they are, as every call into them would wait for good too.
     */
    suspend fun stop() {
        val tests = synchronized(lock) {
            closed = true
            renderers.keys.toList().forEach(::removeRenderers)
            micTests.toList().also { micTests.clear() }
        }
        tests.forEach { test -> later { test.release() } }
        nativeCalls.close()
        val drained = drained()
        watchdog.cancel()
        if (!drained) {
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_NATIVE_STALLED,
                message = "Media stalled; the native stack is left open at stop",
            )
            return
        }
        val open = synchronized(lock) {
            videoSources.clear()
            limitedSources.clear()
            // The newest first: a limited source closes before the one whose frames it takes.
            locals.values.reversed().also { locals.clear() }
        }
        open.forEach { it.close() }
        native.close()
    }

    /** Waits for the queue to run out: true once it did, false when media stalled first. */
    private suspend fun drained(): Boolean = coroutineScope {
        val stall = async { stalledFlow.first { it } }
        select {
            queue.onJoin { true }
            stall.onAwait { false }
        }.also { stall.cancel() }
    }
}

/**
 * Loud enough to send, from [levels]: from a level at or above [threshold] until [hangover] after the last such level.
 * Answers on each level, so it needs levels at a steady pace; changes only.
 */
internal fun loudnessSpeech(
    levels: Flow<Double>,
    threshold: Double,
    hangover: Duration,
    timeSource: TimeSource,
): Flow<Boolean> = flow {
    var lastLoud: TimeMark? = null
    levels.collect { level ->
        if (level >= threshold) lastLoud = timeSource.markNow()
        emit(lastLoud?.let { it.elapsedNow() <= hangover } ?: false)
    }
}.distinctUntilChanged()

/** A native call queued with how long it may run before media counts as stalled. */
private data class QueuedCall(val limit: Duration, val call: suspend () -> Unit)

/** The queue's running call: [seq] tells two calls with the same [limit] apart. */
private data class RunningCall(val seq: Long, val limit: Duration)

/** A local video source's role, the format it is captured at, what it shows and when that goes out. */
private class VideoSource(
    val role: SourceKind,
    val format: VideoFormat,
    val content: VideoContent,
    val still: StillPicture,
)

/** [source] as viewers held to [limit] are sent it. */
private data class LimitedSource(val source: LocalSourceId, val limit: VideoLimit)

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
        if (!isNativeFailure(e)) throw e
        failed(e)
    }

/** Whether [error] is an exception or the native library's own failure, which it throws as a plain [Error]. */
internal fun isNativeFailure(error: Throwable): Boolean = error is Exception || error::class == Error::class
