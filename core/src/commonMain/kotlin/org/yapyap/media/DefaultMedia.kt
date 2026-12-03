package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.transport.webrtc.port.MediaTracks
import kotlin.uuid.Uuid

/**
 * [Media] over the platform's [MediaNative], and the registry behind the ids (docs/av/design.md §8.1): every
 * native track lives here, local sources by [LocalSourceId] and received streams by [RemoteStreamId], and the
 * layers pass only the ids. Devices are listed only while someone watches them (a headless relay never touches
 * its audio system).
 *
 * Owns [native]: [close] closes the local sources, then the native stack. Remote tracks belong to their
 * connections, which free them; the transport ends each one here first ([remoteEnded]).
 */
internal class DefaultMedia(private val native: MediaNative, scope: CoroutineScope) : Media, MediaTracks,
    AutoCloseable {
    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())

    private val locals = MutableStateFlow<Map<LocalSourceId, WebRtcMedia.Track>>(emptyMap())
    private val remotes = MutableStateFlow<Map<RemoteStreamId, WebRtcMedia.Track>>(emptyMap())

    /**
     * Takes [track] in as a local source; it must be built on [native]'s factory. Closing the source closes the
     * track.
     */
    fun addLocal(track: WebRtcMedia.Track): LocalSourceId {
        val id = LocalSourceId(Uuid.random())
        locals.update { it + (id to track) }
        return id
    }

    /** Closes [source]'s track; senders still holding it stop sending. */
    fun closeLocal(source: LocalSourceId) {
        locals.getAndUpdate { it - source }[source]?.close()
    }

    /** The received track behind [stream]; null once it ended. */
    fun remoteTrack(stream: RemoteStreamId): WebRtcMedia.Track? = remotes.value[stream]

    override fun local(source: LocalSourceId): WebRtcMedia.Track? = locals.value[source]

    override fun remoteAdded(track: WebRtcMedia.Track): RemoteStreamId {
        val id = RemoteStreamId(Uuid.random())
        remotes.update { it + (id to track) }
        return id
    }

    override fun remoteEnded(stream: RemoteStreamId) {
        remotes.update { it - stream }
    }

    override fun close() {
        locals.getAndUpdate { emptyMap() }.values.forEach { it.close() }
        native.close()
    }
}
