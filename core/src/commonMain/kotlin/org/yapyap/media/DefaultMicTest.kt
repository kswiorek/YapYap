package org.yapyap.media

import io.ktor.client.webrtc.TrackEvent
import io.ktor.client.webrtc.WebRtc
import io.ktor.client.webrtc.WebRtcEngine
import io.ktor.client.webrtc.WebRtcMedia
import io.ktor.client.webrtc.WebRtcPeerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.LogLevel
import org.yapyap.logging.guarded
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.transport.webrtc.backend.withMicrophoneTuned
import org.yapyap.transport.webrtc.stats.WebRtcStatsParser
import org.yapyap.transport.webrtc.types.VoiceLimit
import org.yapyap.transport.webrtc.types.WebRtcMediaKind

/**
 * The mic test's loopback call (docs/modules/av/design.md §12.4.9): [sender] sends the microphone [source] to [receiver],
 * both throwaway connections on the media engine, connected in-process with no ICE servers. The received
 * stream is registered with [media] like a call's, so the audio module plays it once enabled ([setPlayback])
 * and a playout device switch sees it. [level] comes from [sender]'s media-source statistics.
 *
 * Built by [connect]; [media] owns its end ([DefaultMedia.endMicTest]), which calls [release].
 */
internal class DefaultMicTest private constructor(
    private val media: DefaultMedia,
    private val source: LocalSourceId,
    private val sender: WebRtcPeerConnection,
    private val receiver: WebRtcPeerConnection,
    private val scope: CoroutineScope,
) : MicTest {
    private val levelMutable = MutableStateFlow(0f)
    override val level: StateFlow<Float> = levelMutable.asStateFlow()
    private val inputLevelMutable = MutableStateFlow(0f)
    override val inputLevel: StateFlow<Float> = inputLevelMutable.asStateFlow()

    // Every level read, repeats included: a loudness gate answers on each one.
    private val readings = MutableSharedFlow<Double>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val playback = MutableStateFlow(false)
    private val stream = MutableStateFlow<RemoteStreamId?>(null)

    private val gateOpen = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> = gateOpen.asStateFlow()

    override val playbackAvailable: StateFlow<Boolean> =
        stream.map { it != null }.stateIn(scope, SharingStarted.Eagerly, false)

    override fun setPlayback(on: Boolean) {
        playback.value = on
    }

    override fun close() = media.endMicTest(this)

    /**
     * Frees the loopback call and the microphone; once, from [media]'s native queue. The coroutines stop first:
     * a statistics read still running on another thread must not meet a closing connection.
     */
    suspend fun release() {
        scope.coroutineContext[Job]?.cancelAndJoin()
        stream.value?.let(media::remoteEnded)
        receiver.close()
        sender.close()
        media.takeLocal(source)?.close()
    }

    /**
     * Takes the received track in, plays it back as [gate] and the playback ask, and reads the level; before
     * negotiating.
     */
    private fun subscribe(gate: VoiceGate) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            receiver.trackEvents.collect { event ->
                if (event is TrackEvent.Add && event.track.kind == WebRtcMedia.TrackType.AUDIO) {
                    stream.value?.let(media::remoteEnded)
                    stream.value = media.remoteAdded(event.track, SourceKind.MIC.trackId)
                }
            }
        }
        when (gate) {
            is VoiceGate.VoiceActivity -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
                media.speech(gate, readings).collect { gateOpen.value = it }
            }
            VoiceGate.PushToTalk -> gateOpen.value = true
        }
        scope.launch {
            combine(stream, playback, gateOpen) { stream, on, open -> stream?.let { it to (on && open) } }
                .distinctUntilChanged()
                .collect { pair -> pair?.let { (stream, on) -> media.setStreamEnabled(stream, on) } }
        }
        scope.launch {
            while (true) {
                readLevel()?.let { read ->
                    levelMutable.value = read
                    inputLevelMutable.value = media.levelBeforeGain(read.toDouble()).toFloat()
                    readings.emit(read.toDouble())
                }
                delay(media.config.micTestLevelInterval)
            }
        }
    }

    private suspend fun readLevel(): Float? = guarded(
        LogComponent.MEDIA,
        LogEvent.MEDIA_SOURCE_FAILED,
        "Reading the mic test's level failed",
        level = LogLevel.DEBUG,
    ) {
        WebRtcStatsParser.parse(sender.getStatistics()).sources
            .filter { it.kind == WebRtcMediaKind.AUDIO }.mapNotNull { it.audioLevel }.maxOrNull()?.toFloat()
    }

    /** Sends the voice within [limit], as a call does, so that it sounds as others hear it. */
    private suspend fun negotiate(limit: VoiceLimit?) {
        val offer = sender.createOffer()
        sender.setLocalDescription(offer)
        receiver.setRemoteDescription(offer)
        val answer = receiver.createAnswer()
        receiver.setLocalDescription(answer)
        val tuned = withMicrophoneTuned(answer.sdp, sender = offer.sdp, limit)
        sender.setRemoteDescription(WebRtc.SessionDescription(WebRtc.SessionDescriptionType.ANSWER, tuned))
    }

    /** Negotiates again each time the voice limit is no longer [negotiated], the one the test started with. */
    private fun followVoiceLimit(negotiated: VoiceLimit?) {
        scope.launch {
            media.voiceLimit.dropWhile { it == negotiated }.collect { limit ->
                guarded(
                    LogComponent.MEDIA,
                    LogEvent.MEDIA_SOURCE_FAILED,
                    "Changing the mic test's voice limit failed",
                ) { negotiate(limit) }
            }
        }
    }

    /** Candidates cross once both descriptions are set; the replay holds the ones gathered before. */
    private fun exchangeCandidates() {
        scope.launch { sender.iceCandidates.collect { receiver.addIceCandidate(it) } }
        scope.launch { receiver.iceCandidates.collect { sender.addIceCandidate(it) } }
    }

    companion object {
        // Deep enough for every candidate of one in-process connection.
        private const val CANDIDATE_REPLAY = 64

        /**
         * Builds the loopback call around [track], the microphone behind [source], on [engine], gated by [gate]; its
         * coroutines are children of [parent]. Throws when the connections cannot be built or negotiated, having freed them
         * (not [source]: the caller's).
         */
        suspend fun connect(
            media: DefaultMedia,
            engine: WebRtcEngine,
            source: LocalSourceId,
            track: WebRtcMedia.Track,
            gate: VoiceGate,
            parent: CoroutineScope,
        ): DefaultMicTest {
            val sender = engine.createPeerConnection { iceCandidatesReplay = CANDIDATE_REPLAY }
            val receiver = try {
                engine.createPeerConnection { iceCandidatesReplay = CANDIDATE_REPLAY }
            } catch (e: Exception) {
                sender.close()
                throw e
            }
            val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
            val test = DefaultMicTest(media, source, sender, receiver, scope)
            try {
                test.subscribe(gate)
                sender.addTrack(track)
                val limit = media.voiceLimit.value
                test.negotiate(limit)
                test.exchangeCandidates()
                test.followVoiceLimit(limit)
            } catch (e: Exception) {
                withContext(NonCancellable) { scope.coroutineContext[Job]?.cancelAndJoin() }
                test.stream.value?.let(media::remoteEnded)
                receiver.close()
                sender.close()
                throw e
            }
            return test
        }
    }
}
