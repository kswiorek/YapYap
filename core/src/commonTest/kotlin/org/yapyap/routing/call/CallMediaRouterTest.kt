package org.yapyap.routing.call

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.yapyap.crypto.e2ee.testTransportLimits
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.routing.link.LinkKeeper
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.FakeIdentityResolverForRouter
import org.yapyap.routing.router.FileLimits
import org.yapyap.routing.router.PassthroughFakeEnvelopeProtectionService
import org.yapyap.routing.router.PeerConnectionState
import org.yapyap.routing.router.RouterConfig
import org.yapyap.routing.router.RoutingContext
import org.yapyap.routing.router.testTorPeers
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.tor.RecordingTorTransport
import org.yapyap.transport.webrtc.RecordingWebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcConnectionStats
import org.yapyap.transport.webrtc.types.WebRtcInboundRtpStats
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcMediaSourceStats
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CallMediaRouterTest {

    private val localDevice = PeerId("callmedia-local-device")
    private val peerDevice = PeerId("callmedia-peer-device")
    private val otherDevice = PeerId("callmedia-other-device")
    private val localAccount = AccountId("callmedia-local-account")
    private val peerAccount = AccountId("callmedia-peer-account")
    private val source = LocalSourceId(Uuid.random())

    private class Setup(
        val webRtc: RecordingWebRtcTransport,
        val handles: CallHandles,
        val router: CallMediaRouter,
    )

    private fun setup(
        clock: Clock = FakeClock(epochSeconds(10_000L)),
        routerConfig: RouterConfig = RouterConfig()
    ): Setup {
        val tor = RecordingTorTransport()
        val webRtc = RecordingWebRtcTransport()
        val identity = FakeIdentityResolverForRouter(
            localDevice = DeviceIdentity(
                deviceId = localDevice,
                signingKey = SigningPublicKey(byteArrayOf(1)),
                encryptionKey = EncryptionPublicKey(byteArrayOf(2)),
            ),
            peersByAccount = mapOf(
                localAccount to listOf(localDevice),
                peerAccount to listOf(peerDevice),
            ),
        )
        val ctx = RoutingContext(
            localIdentity = identity,
            localDeviceId = localDevice,
            devices = identity,
            torTransport = tor,
            webRtcTransport = webRtc,
            torPeers = testTorPeers(identity, tor),
            transportLimits = testTransportLimits(),
            fileLimits = FileLimits(220 * 1024, 220 * 1024, maxSealBytes = 64 * 1024),
            envelopeProtections = PassthroughFakeEnvelopeProtectionService(),
            clock = clock,
            routerConfig = MutableStateFlow(routerConfig),
        )
        val handles = CallHandles()
        val linkKeeper = LinkKeeper(
            name = "test-webrtc",
            sessions = webRtc,
            targets = { emptyList() },
            ready = MutableStateFlow(true),
            config = MutableStateFlow(routerConfig.webrtcLinkKeeperConfig),
            clock = ctx.clock,
        )
        return Setup(webRtc, handles, CallMediaRouter(ctx, handles, linkKeeper))
    }

    private fun connected(device: PeerId) = WebRtcSessionState(device, WebRtcSessionPhase.CONNECTED)

    private suspend fun awaitUntil(condition: () -> Boolean) {
        withTimeout(5.seconds) {
            while (!condition()) yield()
        }
    }

    /** Lets the router's collector run through pending state changes. */
    private suspend fun settle() = repeat(5) { yield() }

    /**
     * Runs [block] with a fresh router scope on the test's own dispatcher. The scope is its own job, not a child of
     * the test's runBlocking, so a session opening it started is cancelled here rather than holding the test open.
     */
    private fun routerTest(block: suspend (Setup, CoroutineScope) -> Unit) = routerTestWith(setup(), block)

    private fun routerTestWith(s: Setup, block: suspend (Setup, CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(coroutineContext.minusKey(Job) + SupervisorJob())
        try {
            block(s, scope)
        } finally {
            scope.cancel()
        }
    }

    /** Reads one second later on every call, so a link await reaches its deadline without waiting in real time. */
    private class TickingClock : Clock {
        private var reads = 0L

        override fun now(): Instant = epochSeconds(10_000L + reads++)
    }

    @Test
    fun setRoutes_deviceConnected_attachesTheSourceOnce() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(s.handles.handleOf(peerDevice))))

        awaitUntil { s.webRtc.attachedTracks.isNotEmpty() }
        settle()

        assertEquals(listOf(peerDevice to source), s.webRtc.attachedTracks)
        assertTrue(s.webRtc.detachedTracks.isEmpty())
    }

    @Test
    fun setRoutes_emptied_detachesTheSource() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(s.handles.handleOf(peerDevice))))
        awaitUntil { s.webRtc.attachedTracks.isNotEmpty() }

        s.router.setRoutes(emptyMap())

        awaitUntil { s.webRtc.detachedTracks.isNotEmpty() }
        assertEquals(listOf(peerDevice to source), s.webRtc.detachedTracks)
    }

    @Test
    fun setRoutes_sourceReplaced_pausesTheOldOneEverywhereBeforeTheNewOneStarts() = routerTest { s, scope ->
        val devices = listOf(peerDevice, otherDevice)
        devices.forEach { s.webRtc.setSessionState(connected(it)) }
        val handles = devices.map(s.handles::handleOf).toSet()
        val next = LocalSourceId(Uuid.random())
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to handles))
        awaitUntil { s.webRtc.attachedTracks.size == 2 }
        s.webRtc.trackCalls.clear()

        s.router.setRoutes(mapOf(next to handles))

        awaitUntil { s.webRtc.trackCalls.size == 4 }
        assertEquals(listOf(source, source, next, next), s.webRtc.trackCalls)
    }

    @Test
    fun sessionClosedThenConnectedAgain_reattachesTheSource() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(s.handles.handleOf(peerDevice))))
        awaitUntil { s.webRtc.attachedTracks.size == 1 }

        s.webRtc.setSessionState(WebRtcSessionState(peerDevice, WebRtcSessionPhase.CLOSED))
        settle()
        s.webRtc.setSessionState(connected(peerDevice))

        awaitUntil { s.webRtc.attachedTracks.size == 2 }
        assertEquals(listOf(peerDevice to source, peerDevice to source), s.webRtc.attachedTracks)
    }

    @Test
    fun sessionReplacedUnseen_newConnectionNumber_reattachesTheSource() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice).copy(connection = 1))
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(s.handles.handleOf(peerDevice))))
        awaitUntil { s.webRtc.attachedTracks.size == 1 }

        // The close and reopen were merged away: only the connection number tells the sessions apart.
        s.webRtc.setSessionState(connected(peerDevice).copy(connection = 2))

        awaitUntil { s.webRtc.attachedTracks.size == 2 }
        assertEquals(listOf(peerDevice to source, peerDevice to source), s.webRtc.attachedTracks)
    }

    @Test
    fun setRoutes_handleWithoutDevice_isIgnored() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        val neverMinted = CallHandle(Uuid.random())
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(neverMinted, s.handles.handleOf(peerDevice))))

        awaitUntil { s.webRtc.attachedTracks.isNotEmpty() }
        settle()

        assertEquals(listOf(peerDevice to source), s.webRtc.attachedTracks)
    }

    // --- inbound streams -----------------------------------------------------------------------------------

    @Test
    fun remoteStreamAdded_audio_tagsTheStreamWithThePeersHandle() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())

        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.AUDIO, "mic"))

        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }
        assertEquals(mapOf(handle to mapOf(stream to SourceKind.MIC)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamEnded_removesTheHandleWhenNoStreamsRemain() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())
        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.AUDIO, "mic"))
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }

        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Ended(peerDevice, stream))

        awaitUntil { s.router.inboundStreams.value.isEmpty() }
        assertEquals(emptyMap(), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamEnded_oneOfTwoStreamsFromOnePeer_keepsTheOther() = routerTest { s, scope ->
        s.router.runIn(scope)
        val audio = RemoteStreamId(Uuid.random())
        val video = RemoteStreamId(Uuid.random())
        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, audio, WebRtcMediaKind.AUDIO, "mic"))
        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, video, WebRtcMediaKind.VIDEO, "camera"))
        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value[handle]?.size == 2 }

        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Ended(peerDevice, video))

        awaitUntil { s.router.inboundStreams.value[handle]?.size == 1 }
        assertEquals(mapOf(handle to mapOf(audio to SourceKind.MIC)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamAdded_cameraTrackId_tagsCamera() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())

        s.webRtc.emitRemoteStream(
            WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.VIDEO, SourceKind.CAMERA.trackId),
        )

        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }
        assertEquals(mapOf(handle to mapOf(stream to SourceKind.CAMERA)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamAdded_screenTrackId_tagsScreen() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())

        s.webRtc.emitRemoteStream(
            WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.VIDEO, SourceKind.SCREEN.trackId),
        )

        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }
        assertEquals(mapOf(handle to mapOf(stream to SourceKind.SCREEN)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamAdded_audioWithUnknownId_tagsMic() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())

        s.webRtc.emitRemoteStream(
            WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.AUDIO, "unknown-track"),
        )

        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }
        assertEquals(mapOf(handle to mapOf(stream to SourceKind.MIC)), s.router.inboundStreams.value)
    }

    @Test
    fun remoteStreamAdded_videoWithUnknownId_isIgnored() = routerTest { s, scope ->
        s.router.runIn(scope)
        val stream = RemoteStreamId(Uuid.random())

        val audio = RemoteStreamId(Uuid.random())

        s.webRtc.emitRemoteStream(
            WebRtcRemoteStreamEvent.Added(peerDevice, stream, WebRtcMediaKind.VIDEO, "unknown-track"),
        )
        // Events are handled in order: once the later audio is in, the video was seen and dropped.
        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, audio, WebRtcMediaKind.AUDIO, "mic"))
        val handle = s.handles.handleOf(peerDevice)
        awaitUntil { s.router.inboundStreams.value.isNotEmpty() }

        assertEquals(mapOf(handle to mapOf(audio to SourceKind.MIC)), s.router.inboundStreams.value)
    }

    // --- connections and audio levels ----------------------------------------------------------------------

    @Test
    fun connections_routedDeviceWithoutSession_isConnectingThenConnected() = routerTest { s, scope ->
        s.router.runIn(scope)
        val handle = s.handles.handleOf(peerDevice)
        s.router.setRoutes(mapOf(source to setOf(handle)))
        awaitUntil { s.router.connections.value[handle] == PeerConnectionState.CONNECTING }

        s.webRtc.setSessionState(connected(peerDevice))

        awaitUntil { s.router.connections.value[handle] == PeerConnectionState.CONNECTED }
    }

    @Test
    fun connections_openTimesOut_isFailed() = routerTestWith(
        setup(clock = TickingClock(), routerConfig = RouterConfig(sessionAwaitTimeout = 1.seconds)),
    ) { s, scope ->
        s.router.runIn(scope)
        val handle = s.handles.handleOf(peerDevice)
        s.router.setRoutes(mapOf(source to setOf(handle)))

        awaitUntil { s.router.connections.value[handle] == PeerConnectionState.FAILED }
    }

    @Test
    fun audioLevels_connectedDeviceWithStats_reportsLoudestInboundAndOwnSource() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        s.webRtc.statsByPeer[peerDevice] = WebRtcConnectionStats(
            selectedPair = null,
            inbound = listOf(
                WebRtcInboundRtpStats(
                    kind = WebRtcMediaKind.AUDIO,
                    trackId = null,
                    mid = null,
                    packetsReceived = 1,
                    packetsLost = 0,
                    audioLevel = 0.4,
                ),
            ),
            outbound = emptyList(),
            sources = listOf(WebRtcMediaSourceStats(WebRtcMediaKind.AUDIO, trackId = null, audioLevel = 0.7)),
        )
        val handle = s.handles.handleOf(peerDevice)
        s.router.runIn(scope)
        s.router.setRoutes(mapOf(source to setOf(handle)))

        awaitUntil { s.router.audioLevels.value == CallAudioLevels(0.7, mapOf(handle to 0.4)) }
    }

    @Test
    fun audioLevels_screenAudio_isNotSpeech() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        val mic = RemoteStreamId(Uuid.random())
        val screenAudio = RemoteStreamId(Uuid.random())
        fun inbound(stream: RemoteStreamId, level: Double) = WebRtcInboundRtpStats(
            kind = WebRtcMediaKind.AUDIO,
            trackId = null,
            mid = null,
            packetsReceived = 1,
            packetsLost = 0,
            audioLevel = level,
            stream = stream,
        )
        s.webRtc.statsByPeer[peerDevice] = WebRtcConnectionStats(
            selectedPair = null,
            inbound = listOf(inbound(mic, 0.1), inbound(screenAudio, 0.9)),
            outbound = emptyList(),
            sources = emptyList(),
        )
        val handle = s.handles.handleOf(peerDevice)
        s.router.runIn(scope)
        s.webRtc.emitRemoteStream(WebRtcRemoteStreamEvent.Added(peerDevice, mic, WebRtcMediaKind.AUDIO, "mic"))
        s.webRtc.emitRemoteStream(
            WebRtcRemoteStreamEvent.Added(peerDevice, screenAudio, WebRtcMediaKind.AUDIO, "screen-audio"),
        )
        s.router.setRoutes(mapOf(source to setOf(handle)))

        awaitUntil { s.router.audioLevels.value.byHandle[handle] == 0.1 }
    }

    @Test
    fun audioLevels_noMediaHandles_isNone() = routerTest { s, scope ->
        s.webRtc.setSessionState(connected(peerDevice))
        s.router.runIn(scope)

        settle()

        assertEquals(CallAudioLevels.NONE, s.router.audioLevels.value)
    }
}
