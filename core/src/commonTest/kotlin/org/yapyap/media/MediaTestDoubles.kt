package org.yapyap.media

import io.ktor.client.webrtc.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow

/** A [MediaNative] whose device list the test sets; [activeCollectors] counts how many listings are running. */
internal class FakeMediaNative : MediaNative {
    private val devicesFlow = MutableStateFlow<List<MediaDevice>>(emptyList())

    var activeCollectors: Int = 0
        private set

    override val engine: WebRtcEngine
        get() = error("not used")

    override fun devices(): Flow<List<MediaDevice>> = flow {
        activeCollectors++
        try {
            devicesFlow.collect { emit(it) }
        } finally {
            activeCollectors--
        }
    }

    fun setDevices(devices: List<MediaDevice>) {
        devicesFlow.value = devices
    }

    var closed: Boolean = false
        private set

    override fun close() {
        closed = true
    }
}

/** A local or remote track whose [closed] flag records whether its owner closed it. */
internal class FakeTrack(override val id: String) : WebRtcMedia.Track {
    override val kind: WebRtcMedia.TrackType = WebRtcMedia.TrackType.AUDIO
    override var enabled: Boolean = true
        private set

    var closed: Boolean = false
        private set

    override fun enable(enabled: Boolean) {
        this.enabled = enabled
    }

    override fun close() {
        closed = true
    }
}
