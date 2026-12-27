package org.yapyap.routing.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.presence.PeerPacketHarness
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.PeerConnectionState
import org.yapyap.testfixtures.TestStores
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcInboundRtpStats
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcMediaSourceStats
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class CallMediaRouterTest {

    private val peerDevice = PeerId("callmedia-peer-device")
    private val otherDevice = PeerId("callmedia-other-device")
    private val source = LocalSourceId(Uuid.random())
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    /** A started router over a harness; `run` lets its collectors take in what the test just did. */
    private inner class Setup(private val scope: TestScope) {
        val h = PeerPacketHarness(scope, stores, devices = mapOf(AccountId("callmedia-peer-account") to listOf(peerDevice)))
        val webRtc get() = h.webRtc
        val handles get() = h.handles
        val router get() = h.media

        init {
            router.runIn(scope.backgroundScope)
        }

        fun run() = scope.runCurrent()

        fun routeTo(vararg devices: PeerId, from: LocalSourceId = source) {
            router.setRoutes(mapOf(from to devices.map(handles::handleOf).toSet()))
            run()
        }

        fun session(state: WebRtcSessionState) {
            webRtc.setSessionState(state)
            run()
        }

        suspend fun stream(event: WebRtcRemoteStreamEvent) {
            webRtc.emitRemoteStream(event)
            run()
        }
    }

    private fun connected(device: PeerId) = WebRtcSessionState(device, WebRtcSessionPhase.CONNECTED)

    @Test
    fun setRoutes_deviceConnected_attachesTheSourceOnce() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice))

        s.routeTo(peerDevice)

        assertEquals(listOf(peerDevice to source), s.webRtc.attachedTracks)
        assertTrue(s.webRtc.detachedTracks.isEmpty())
    }

    @Test
    fun setRoutes_emptied_detachesTheSource() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice))
        s.routeTo(peerDevice)

        s.router.setRoutes(emptyMap())
        s.run()

        assertEquals(listOf(peerDevice to source), s.webRtc.detachedTracks)
    }

    @Test
    fun setRoutes_sourceReplaced_pausesTheOldOneEverywhereBeforeTheNewOneStarts() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice))
        s.session(connected(otherDevice))
        val next = LocalSourceId(Uuid.random())
        s.routeTo(peerDevice, otherDevice)
        s.webRtc.trackCalls.clear()

        s.routeTo(peerDevice, otherDevice, from = next)

        assertEquals(listOf(source, source, next, next), s.webRtc.trackCalls)
    }

    @Test
    fun sessionClosedThenConnectedAgain_reattachesTheSource() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice))
        s.routeTo(peerDevice)

        s.session(WebRtcSessionState(peerDevice, WebRtcSessionPhase.CLOSED))
        s.session(connected(peerDevice))

        assertEquals(listOf(peerDevice to source, peerDevice to source), s.webRtc.attachedTracks)
    }

    @Test
    fun sessionReplacedUnseen_newConnectionNumber_reattachesTheSource() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice).copy(connection = 1))
        s.routeTo(peerDevice)

        // The close and reopen were merged away: only the connection number tells the sessions apart.
        s.session(connected(peerDevice).copy(connection = 2))

        assertEquals(listOf(peerDevice to source, peerDevice to source), s.webRtc.attachedTracks)
    }

    @Test
    fun setRoutes_handleWithoutDevice_isIgnored() = runTest {
        val s = Setup(this)
        s.session(connected(peerDevice))

        s.router.setRoutes(mapOf(source to setOf(CallHandle(Uuid.random()), s.handles.handleOf(peerDevice))))
        s.run()

        assertEquals(listOf(peerDevice to source), s.webRtc.attachedTracks)
    }

    // --- inbound streams -----------------------------------------------------------------------------------

    private fun added(stream: RemoteStreamId, kind: WebRtcMediaKind, trackId: String) =
        WebRtcRemoteStreamEvent.Added(peerDevice, stream, kind, trackId)

    @Test
    fun remoteStreamAdded_taggedByItsTrackId() = runTest {
        val s = Setup(this)
        val cases = listOf(
            Triple(WebRtcMediaKind.AUDIO, "mic", SourceKind.MIC),
            Triple(WebRtcMediaKind.VIDEO, SourceKind.CAMERA.trackId, SourceKind.CAMERA),
            Triple(WebRtcMediaKind.VIDEO, SourceKind.SCREEN.trackId, SourceKind.SCREEN),
            Triple(WebRtcMediaKind.AUDIO, "unknown-track", SourceKind.MIC),
        )
        for ((kind, trackId, role) in cases) {
            val stream = RemoteStreamId(Uuid.random())

            s.stream(added(stream, kind, trackId))

            val handle = s.handles.handleOf(peerDevice)
            assertEquals(mapOf(handle to mapOf(stream to role)), s.router.inboundStreams.value, "$kind $trackId")
            s.stream(WebRtcRemoteStreamEvent.Ended(peerDevice, stream))
        }
    }

    @Test
    fun remoteStreamEnded_removesTheHandleWhenNoStreamsRemain() = runTest {
        val s = Setup(this)
        val stream = RemoteStreamId(Uuid.random())
        s.stream(added(stream, WebRtcMediaKind.AUDIO, "mic"))
        assertEquals(1, s.router.inboundStreams.value.size)

        s.stream(WebRtcRemoteStreamEvent.Ended(peerDevice, stream))

        assertEquals(emptyMap(), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamEnded_oneOfTwoStreamsFromOnePeer_keepsTheOther() = runTest {
        val s = Setup(this)
        val audio = RemoteStreamId(Uuid.random())
        val video = RemoteStreamId(Uuid.random())
        s.stream(added(audio, WebRtcMediaKind.AUDIO, "mic"))
        s.stream(added(video, WebRtcMediaKind.VIDEO, "camera"))
        val handle = s.handles.handleOf(peerDevice)
        assertEquals(2, s.router.inboundStreams.value[handle]?.size)

        s.stream(WebRtcRemoteStreamEvent.Ended(peerDevice, video))

        assertEquals(mapOf(handle to mapOf(audio to SourceKind.MIC)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamAdded_videoWithUnknownId_isIgnored() = runTest {
        val s = Setup(this)

        s.stream(added(RemoteStreamId(Uuid.random()), WebRtcMediaKind.VIDEO, "unknown-track"))

        assertEquals(emptyMap(), s.router.inboundStreams.value)
    }

    // --- connections and audio levels ----------------------------------------------------------------------

    @Test
    fun connections_routedDeviceWithoutSession_isConnectingThenConnected() = runTest {
        val s = Setup(this)
        val handle = s.handles.handleOf(peerDevice)
        s.routeTo(peerDevice)
        assertEquals(PeerConnectionState.CONNECTING, s.router.connections.value[handle])

        s.session(connected(peerDevice))

        assertEquals(PeerConnectionState.CONNECTED, s.router.connections.value[handle])
    }

    @Test
    fun connections_openTimesOut_isFailed() = runTest {
        val s = Setup(this)
        val handle = s.handles.handleOf(peerDevice)
        s.routeTo(peerDevice)

        advanceTimeBy(s.h.ctx.routerConfig.value.sessionAwaitTimeout)
        s.run()

        assertEquals(PeerConnectionState.FAILED, s.router.connections.value[handle])
    }

    private fun inboundAudio(level: Double, stream: RemoteStreamId? = null) = WebRtcInboundRtpStats(
        kind = WebRtcMediaKind.AUDIO,
        trackId = null,
        mid = null,
        packetsReceived = 1,
        packetsLost = 0,
        audioLevel = level,
        stream = stream,
    )

    private fun stats(inbound: List<WebRtcInboundRtpStats>, sources: List<WebRtcMediaSourceStats> = emptyList()) =
        WebRtcConnectionStats(selectedPair = null, inbound = inbound, outbound = emptyList(), sources = sources)

    private val ownMic = WebRtcMediaSourceStats(WebRtcMediaKind.AUDIO, trackId = null, audioLevel = 0.7)

    @Test
    fun audioLevels_connectedDeviceWithStats_reportsLoudestInboundAndOwnSource() = runTest {
        val s = Setup(this)
        s.webRtc.statsByPeer[peerDevice] = stats(listOf(inboundAudio(0.4)), listOf(ownMic))
        s.session(connected(peerDevice))

        s.routeTo(peerDevice)

        assertEquals(CallAudioLevels(0.7, mapOf(s.handles.handleOf(peerDevice) to 0.4)), s.router.audioLevels.value)
    }

    @Test
    fun audioLevels_screenAudio_isNotSpeech() = runTest {
        val s = Setup(this)
        val mic = RemoteStreamId(Uuid.random())
        val screenAudio = RemoteStreamId(Uuid.random())
        s.webRtc.statsByPeer[peerDevice] = stats(listOf(inboundAudio(0.1, mic), inboundAudio(0.9, screenAudio)))
        s.session(connected(peerDevice))
        s.stream(added(mic, WebRtcMediaKind.AUDIO, "mic"))
        s.stream(added(screenAudio, WebRtcMediaKind.AUDIO, "screen-audio"))

        s.routeTo(peerDevice)
        // The first read may come before both streams are known.
        advanceTimeBy(s.h.ctx.routerConfig.value.callStatsInterval)
        s.run()

        assertEquals(0.1, s.router.audioLevels.value.byHandle[s.handles.handleOf(peerDevice)])
    }

    @Test
    fun audioLevels_noMediaHandles_isNone() = runTest {
        val s = Setup(this)
        s.webRtc.statsByPeer[peerDevice] = stats(listOf(inboundAudio(0.4)), listOf(ownMic))
        s.session(connected(peerDevice))

        advanceTimeBy(s.h.ctx.routerConfig.value.callStatsInterval * 3)

        assertEquals(CallAudioLevels.NONE, s.router.audioLevels.value)
    }
}
