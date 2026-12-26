package org.yapyap.transport.webrtc.backend

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.transport.webrtc.types.FileChannelId
import org.yapyap.transport.webrtc.types.OutgoingWebRtcSignal
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcEnvelopeFrame
import org.yapyap.transport.webrtc.types.WebRtcFileChannelEvent
import org.yapyap.transport.webrtc.types.WebRtcFileFrame
import org.yapyap.transport.webrtc.types.WebRtcReachability
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent

internal interface WebRtcBackend {
    val outgoingSignals: Flow<OutgoingWebRtcSignal>

    /** Envelope frames (never file bytes): stalling file flow never blocks these. */
    val incomingEnvelopeFrames: Flow<WebRtcEnvelopeFrame>

    /** Raw fetch frames on per-fetch file channels (design §6.6): its own flow and buffer. */
    val incomingFileFrames: Flow<WebRtcFileFrame>
    val sessionEvents: Flow<WebRtcSessionEvent>
    val fileChannelEvents: Flow<WebRtcFileChannelEvent>

    /** Streams peers send us, started and ended; each is registered with the media service first. */
    val remoteStreamEvents: Flow<WebRtcRemoteStreamEvent>

    /** The latest local reachability probe; null until the first one ends (and after [stop]). */
    val reachability: StateFlow<WebRtcReachability?>

    suspend fun start(localDevice: PeerId)

    suspend fun stop()

    suspend fun openSession(target: PeerId)

    suspend fun handleRemoteSignal(signal: WebRtcSignal)

    /**
     * True iff the envelope data channel to [target] is open and can carry data immediately.
     * False while the session is still negotiating or after it failed/closed.
     */
    fun hasSession(target: PeerId): Boolean

    /**
     * Whether the open channel to [target] has no connection under it right now. A lost peer shows this way within
     * seconds, long before its session is given up.
     */
    fun isInDoubt(target: PeerId): Boolean

    /**
     * Whether [signal] still speaks for the live session with its target: false once that session has failed,
     * closed or been replaced. A refusal always does: it answers an offer, not a session of ours.
     */
    fun isCurrent(signal: WebRtcSignal): Boolean

    suspend fun closeSession(target: PeerId)

    suspend fun sendEnvelope(target: PeerId, payload: ByteArray)

    /**
     * Open a per-fetch file channel on the existing session (design §6.6). The backend
     * mints the handle; routing never builds label strings. File channels are always
     * reliable (ordered, no retransmit or lifetime limit), whatever the shared config says.
     */
    suspend fun openFileChannel(target: PeerId): FileChannelId

    /** Close one per-fetch file channel; the session stays up. */
    suspend fun closeFileChannel(channel: FileChannelId)

    /** Send one fetch frame on [channel]'s data channel. */
    suspend fun sendFileFrame(channel: FileChannelId, payload: ByteArray)

    /**
     * Suspend until [channel]'s SCTP buffered amount drops at or below [thresholdBytes].
     * Woken by the channel's low-threshold event, with a periodic re-read of the live amount as a
     * safety net; a closed channel returns at once.
     */
    suspend fun awaitBufferedBelow(channel: FileChannelId, thresholdBytes: Long)

    /**
     * Sends [source]'s local track to [target] on the existing session (docs/modules/av/design.md §7.3). There is one
     * sender per track id (the role): the first attach of an id adds it, which renegotiates; a later one resumes
     * it without renegotiating, and a new source of the same id (a reopened microphone, a new share) takes it over
     * from the old one. Fails when there is no session or the source is closed; never opens a session.
     */
    suspend fun attachTrack(target: PeerId, source: LocalSourceId)

    /**
     * Stops sending [source] to [target] without renegotiating: the sender stays, paused, for a later
     * [attachTrack]. Does nothing without a session, or when [source] is not what its sender sends now.
     */
    suspend fun detachTrack(target: PeerId, source: LocalSourceId)

    /** One statistics snapshot of [peer]'s session (docs/modules/webrtc-health.md §3); null without a session. */
    suspend fun stats(peer: PeerId): WebRtcConnectionStats?
}

