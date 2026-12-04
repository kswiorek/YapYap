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
 * Owns [native]: [close] closes the local sources, then the native stack. Remote tracks belong to their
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
    scope: CoroutineScope,
    nativeContext: CoroutineContext = Dispatchers.IO,
) : Media, MediaTracks, CallMedia, AutoCloseable {
    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())

    private val nativeCalls = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch(nativeContext) {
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
    }

    // Guards the maps, and the queueing of the native calls that follow them.
    private val lock = SynchronizedObject()
    private val locals = mutableMapOf<LocalSourceId, WebRtcMedia.Track>()
    private val remotes = mutableMapOf<RemoteStreamId, WebRtcMedia.Track>()

    /**
     * Takes [track] in as a local source; it must be built on [native]'s factory. Closing the source closes the
     * track.
     */
    fun addLocal(track: WebRtcMedia.Track): LocalSourceId {
        val id = LocalSourceId(Uuid.random())
        synchronized(lock) { locals[id] = track }
        return id
    }

    /** The received track behind [stream]; null once it ended. */
    fun remoteTrack(stream: RemoteStreamId): WebRtcMedia.Track? = synchronized(lock) { remotes[stream] }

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

    override fun setSourceEnabled(source: LocalSourceId, enabled: Boolean) {
        synchronized(lock) { locals[source]?.let { track -> later { track.enable(enabled) } } }
    }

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

    /** Closes the local sources and the native stack, after the queued calls; at node stop, never on the GUI's thread. */
    override fun close() {
        nativeCalls.close()
        val open = synchronized(lock) { locals.values.toList().also { locals.clear() } }
        open.forEach { it.close() }
        native.close()
    }
}
