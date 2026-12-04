package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.internal.SynchronizedObject
import kotlinx.coroutines.internal.synchronized
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.port.MediaTracks
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid

/**
 * [Media] over the platform's [MediaNative], and the registry behind the ids (docs/av/design.md §8.1): every
 * native track lives here, local sources by [LocalSourceId] and received streams by [RemoteStreamId], and the
 * layers pass only the ids. Devices are listed only while someone watches them (a headless relay never touches
 * its audio system). Calls drive it through [CallMedia].
 *
 * Owns [native]: [stop] closes the local sources, then the native stack. Remote tracks belong to their
 * connections, which free them; the transport ends each one here first ([remoteEnded]).
 *
 * A received stream starts switched off and stays off until the call enables it ([setStreamEnabled]), so it never
 * plays before the call decides it should.
 *
 * Native calls (opening the microphone, enable, close, switching devices) never run on the caller's thread: a
 * native call can block for as long as the platform's audio system does, and the caller may be the GUI's. They run
 * in order on one media coroutine, queued under the lock with the state change they follow, so they apply in the
 * order of the changes, and a device switch sees every microphone opened before it.
 */
@OptIn(InternalCoroutinesApi::class)
internal class DefaultMedia(
    private val native: MediaNative,
    private val scope: CoroutineScope,
    private val nativeContext: CoroutineContext = Dispatchers.IO,
) : Media, MediaTracks, CallMedia {
    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())

    private val nativeCalls = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val queue = scope.launch(nativeContext) {
        for (call in nativeCalls) {
            try {
                call()
            } catch (e: Exception) {
                AppLog.warn(
                    component = LogComponent.MEDIA,
                    event = LogEvent.MEDIA_SOURCE_FAILED,
                    message = "Native media call failed",
                    fields = mapOf("error" to e.toString()),
                )
            }
        }
    }

    // Guards the maps, and the queueing of the native calls that follow them.
    private val lock = SynchronizedObject()
    private val locals = mutableMapOf<LocalSourceId, WebRtcMedia.Track>()
    private val remotes = mutableMapOf<RemoteStreamId, WebRtcMedia.Track>()
    private val micTests = mutableSetOf<DefaultMicTest>()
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

    override fun remoteTrack(stream: RemoteStreamId): WebRtcMedia.Track? = synchronized(lock) { remotes[stream] }

    override suspend fun openMic(options: AudioOptions): LocalSourceId? {
        val opened = CompletableDeferred<LocalSourceId?>()
        val queued = later {
            opened.complete(
                try {
                    addLocal(native.openMic(options))
                } catch (e: CancellationException) {
                    opened.complete(null)
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Microphone could not be opened",
                        fields = mapOf("error" to e.toString()),
                    )
                    null
                }
            )
        }
        // Closed media runs nothing more: no microphone.
        if (!queued) return null
        val id = opened.await() ?: return null
        AppLog.info(
            component = LogComponent.MEDIA,
            event = LogEvent.MEDIA_SOURCE_OPENED,
            message = "Microphone opened",
            fields = mapOf("source" to id.value),
        )
        return id
    }

    override suspend fun open(device: MediaDeviceId, quality: CaptureQuality): OpenResult {
        val opened = CompletableDeferred<OpenResult>()
        val queued = later {
            opened.complete(
                try {
                    OpenResult.Opened(addLocal(native.openVideo(device, quality)))
                } catch (e: CancellationException) {
                    opened.complete(OpenResult.Failed)
                    throw e
                } catch (e: MediaDeviceGoneException) {
                    OpenResult.DeviceGone
                } catch (e: Exception) {
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Video source could not be opened",
                        fields = mapOf("device" to device.value, "error" to e.toString()),
                    )
                    OpenResult.Failed
                }
            )
        }
        if (!queued) return OpenResult.Failed
        val result = opened.await()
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

    override suspend fun listScreens(): List<MediaDevice> {
        val listed = CompletableDeferred<List<MediaDevice>>()
        val queued = later {
            listed.complete(
                try {
                    native.screens()
                } catch (e: CancellationException) {
                    listed.complete(emptyList())
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(
                        component = LogComponent.MEDIA,
                        event = LogEvent.MEDIA_SOURCE_FAILED,
                        message = "Screens could not be listed",
                        fields = mapOf("error" to e.toString()),
                    )
                    emptyList()
                }
            )
        }
        return if (queued) listed.await() else emptyList()
    }

    override fun localTrack(source: LocalSourceId): WebRtcMedia.Track? = local(source)

    override fun close(source: LocalSourceId) = closeSource(source)

    override fun setSourceEnabled(source: LocalSourceId, enabled: Boolean) {
        synchronized(lock) { locals[source]?.let { track -> later { track.enable(enabled) } } }
    }

    override fun isOpen(source: LocalSourceId): Boolean = synchronized(lock) { source in locals }

    override fun closeSource(source: LocalSourceId) {
        synchronized(lock) { locals.remove(source)?.let { track -> later { track.close() } } }
    }

    override fun setStreamEnabled(stream: RemoteStreamId, enabled: Boolean) {
        synchronized(lock) { remotes[stream]?.let { track -> later { track.enable(enabled) } } }
    }

    override fun setCaptureDevice(device: MediaDeviceId?) {
        later {
            val active = synchronized(lock) { locals.values.any { it.kind == WebRtcMedia.TrackType.AUDIO } }
            native.setRecordingDevice(device, active)
        }
    }

    override suspend fun setPlayoutDevice(device: MediaDeviceId?) {
        later {
            val active = synchronized(lock) { remotes.values.any { it.kind == WebRtcMedia.TrackType.AUDIO } }
            native.setPlayoutDevice(device, active)
        }
    }

    override suspend fun micTest(audio: AudioOptions): MicTest? {
        val source = openMic(audio) ?: return null
        val track = local(source) ?: return null
        val test = try {
            withContext(nativeContext) {
                DefaultMicTest.connect(
                    this@DefaultMedia,
                    native.engine,
                    source,
                    track,
                    scope
                )
            }
        } catch (e: CancellationException) {
            closeSource(source)
            throw e
        } catch (e: Exception) {
            AppLog.warn(
                component = LogComponent.MEDIA,
                event = LogEvent.MEDIA_SOURCE_FAILED,
                message = "Mic test could not start",
                fields = mapOf("error" to e.toString()),
            )
            closeSource(source)
            return null
        }
        val kept = synchronized(lock) { !closed && micTests.add(test) }
        if (!kept) {
            test.release()
            return null
        }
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
        val id = RemoteStreamId(Uuid.random())
        synchronized(lock) {
            remotes[id] = track
            later { track.enable(false) }
        }
        return id
    }

    override fun remoteEnded(stream: RemoteStreamId) {
        synchronized(lock) { remotes.remove(stream) }
    }

    /**
     * Queues a native call, called under [lock] where it follows a state change so calls keep the order of the
     * changes; false once media is closed.
     */
    private fun later(call: suspend () -> Unit): Boolean = nativeCalls.trySend(call).isSuccess

    /**
     * Ends the mic tests, closes the local sources and the native stack, at node stop: the native calls already
     * queued run first, so none meets a disposed engine.
     */
    suspend fun stop() {
        val tests = synchronized(lock) {
            closed = true
            micTests.toList().also { micTests.clear() }
        }
        tests.forEach { test -> later { test.release() } }
        nativeCalls.close()
        queue.join()
        val open = synchronized(lock) { locals.values.toList().also { locals.clear() } }
        open.forEach { it.close() }
        native.close()
    }
}
