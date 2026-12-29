package org.yapyap.media

import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.media.video.CustomVideoSource
import io.ktor.client.webrtc.media.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.WebRtcSignal
import org.yapyap.protocol.envelopes.WebRtcSignalKind
import org.yapyap.transport.webrtc.types.WebRtcMediaKind
import org.yapyap.transport.webrtc.types.WebRtcRemoteStreamEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import kotlin.test.Test
import kotlin.test.assertNotEquals
import org.yapyap.protocol.RemoteStreamId
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two real WebRTC peers in one process, with synthetic audio and no sound card. Opt-in: run with
 * `-PintegrationTests=true` (see the test task filter in `core/build.gradle.kts`).
 */
class MediaTrackIntegrationTest {

    @Test
    fun attachTrack_connectedSession_trackArrivesWithItsId() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mic = mic(alice)
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(mic.track))

        val added = assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        assertEquals(alice.id, added.peer)
        assertEquals(WebRtcMediaKind.AUDIO, added.kind)
        assertEquals(MIC_TRACK_ID, added.trackId)
        val received = assertNotNull(bob.media.remoteTrack(added.stream))
        assertEquals(MIC_TRACK_ID, received.id)

        mic.startPushing(scope)
        awaitUntil("alice's sound reaches bob") { packetsReceived(bob, alice, added.stream) > 0 }
    }

    @Test
    fun closeSession_withRemoteStream_endsStream() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mic = mic(alice)
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(mic.track))
        val added = assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())

        bob.backend.closeSession(alice.id)

        val ended = assertIs<WebRtcRemoteStreamEvent.Ended>(bob.events.receive())
        assertEquals(alice.id, ended.peer)
        assertEquals(added.stream, ended.stream)
        assertNull(bob.media.remoteTrack(added.stream))
    }

    @Test
    fun detachTrack_thenAttach_resumesWithoutNewStream() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mic = mic(alice)
        connect(alice, bob)
        val source = alice.media.addLocal(mic.track)
        alice.backend.attachTrack(bob.id, source)
        val added = assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        mic.startPushing(scope)
        suspend fun packets() = packetsReceived(bob, alice, added.stream)
        awaitUntil("alice's sound reaches bob") { packets() > 0 }

        alice.backend.detachTrack(bob.id, source)
        var stoppedAt = packets()
        awaitUntil("alice's sound stops") {
            delay(500.milliseconds)
            val now = packets()
            (now == stoppedAt).also { stoppedAt = now }
        }
        alice.backend.attachTrack(bob.id, source)

        awaitUntil("alice's sound flows again") { packets() > stoppedAt + 20 }
        assertNull(withTimeoutOrNull(2.seconds) { bob.events.receive() })
        assertNotNull(bob.media.remoteTrack(added.stream))
    }

    /** What [alice] and [bob] each receive in [time]. */
    private suspend fun packetsIn(time: Duration, alice: MediaPeer, bob: MediaPeer): List<Long> {
        suspend fun received() = listOf(alice to bob, bob to alice).map { (peer, other) ->
            checkNotNull(peer.backend.stats(other.id)).inbound.sumOf { it.packetsReceived }
        }
        val before = received()
        delay(time)
        return received().zip(before) { after, earlier -> after - earlier }
    }

    @Test
    fun setVoiceLimit_onOneSideMidCall_holdsBothVoicesUntilLifted() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mics = listOf(mic(alice), mic(bob))
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(mics[0].track))
        assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        bob.backend.attachTrack(alice.id, bob.media.addLocal(mics[1].track))
        assertIs<WebRtcRemoteStreamEvent.Added>(alice.events.receive())
        mics.forEach { it.startPushing(scope) }
        suspend fun awaitPackets(what: String, inTwoSeconds: LongRange) = awaitUntil(what) {
            packetsIn(2.seconds, alice, bob).all { it in inTwoSeconds }
        }
        awaitPackets("50 packets a second both ways", 80L..120L)

        alice.media.setVoiceLimit(Bitrate(16_000))
        awaitPackets("a packet every 60 ms both ways", 25L..42L)

        alice.media.setVoiceLimit(null)
        awaitPackets("50 packets a second both ways again", 80L..120L)
        assertNull(withTimeoutOrNull(1.seconds) { bob.events.receive() }, "a stream ended or came anew")
    }

    @Test
    fun attachTrack_mutedMicrophonesBothWays_sendHardlyAnyPackets() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mics = listOf(mic(alice), mic(bob))
        connect(alice, bob)
        alice.backend.attachTrack(bob.id, alice.media.addLocal(mics[0].track))
        assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        bob.backend.attachTrack(alice.id, bob.media.addLocal(mics[1].track))
        assertIs<WebRtcRemoteStreamEvent.Added>(alice.events.receive())
        mics.forEach { it.startPushing(scope) }
        delay(2.seconds)
        val heard = packetsIn(3.seconds, alice, bob)
        mics.forEach { it.track.enable(false) }
        delay(1.seconds)
        val muted = packetsIn(3.seconds, alice, bob)

        assertTrue(heard.all { it > 100 }, "A microphone that is heard sends 50 packets a second, not $heard in 3 s")
        assertTrue(muted.all { it < 20 }, "A muted one sends one every 400 ms, not $muted in 3 s")
    }

    @Test
    fun staleAnswerToARolledBackOffer_isIgnored_andTheNextAnswerConnects() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val mic = mic(alice)
        // The answer to Alice's first offer, kept to be delivered late, and Bob's answers held back from then on.
        val initialAnswer = CompletableDeferred<WebRtcSignal>()
        var holdBobAnswers = false
        val heldBobAnswers = Channel<WebRtcSignal>(Channel.UNLIMITED)
        route = { signal ->
            if (signal.kind == WebRtcSignalKind.ANSWER) initialAnswer.complete(signal)
            if (signal.source == bob.id && holdBobAnswers) heldBobAnswers.send(signal) else deliver(signal)
        }
        connect(alice, bob)
        val staleAnswer = initialAnswer.await()
        holdBobAnswers = true

        alice.backend.attachTrack(bob.id, alice.media.addLocal(mic.track))
        // Bob's real answer waits; Alice is in HAVE_LOCAL_OFFER for the renegotiation offer, which now has an audio
        // m-line the initial answer never carried.
        val realAnswer = heldBobAnswers.receive()
        assertNotEquals(mediaLines(staleAnswer), mediaLines(realAnswer))
        alice.transport.handleSignal(staleAnswer)
        alice.transport.handleSignal(realAnswer)

        val added = assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        assertEquals(alice.id, added.peer)
        assertEquals(WebRtcMediaKind.AUDIO, added.kind)
        assertEquals(MIC_TRACK_ID, added.trackId)
        // The deferred failure a bad answer schedules would otherwise land after the stream event.
        delay(500.milliseconds)
        assertEquals(WebRtcSessionPhase.CONNECTED, alice.transport.sessionStates.value[bob.id]?.phase)
        assertEquals(WebRtcSessionPhase.CONNECTED, bob.transport.sessionStates.value[alice.id]?.phase)
    }

    @Test
    fun attachTrack_firstVideoAfterPeerVideo_keepsTheSendersOwnId() = mediaCallTest {
        val (alice, bob) = peer(alicePeer) to peer(bobPeer)
        val camera = SyntheticVideo(alice.native.factory, SourceKind.CAMERA.trackId)
        val screen = SyntheticVideo(bob.native.factory, SourceKind.SCREEN.trackId)
        closeAfterPeers {
            camera.dispose()
            screen.dispose()
        }
        connect(alice, bob)
        // Alice's camera is negotiated first, so bob ends up with a video transceiver that has no sender track of its
        // own (the one libwebrtc created while answering alice's offer).
        alice.backend.attachTrack(bob.id, alice.media.addLocal(camera.track))
        val cameraAtBob = assertIs<WebRtcRemoteStreamEvent.Added>(bob.events.receive())
        assertEquals(SourceKind.CAMERA.trackId, cameraAtBob.trackId)

        // Bob's screen is the first video bob sends: its role must reach alice unchanged. addTrack would reuse that
        // empty transceiver and inherit its random sender id, hiding the role.
        bob.backend.attachTrack(alice.id, bob.media.addLocal(screen.track))
        val screenAtAlice = assertIs<WebRtcRemoteStreamEvent.Added>(alice.events.receive())
        assertEquals(SourceKind.SCREEN.trackId, screenAtAlice.trackId)
    }
}

private suspend fun packetsReceived(at: MediaPeer, from: MediaPeer, stream: RemoteStreamId): Long =
    at.backend.stats(from.id)?.inbound?.firstOrNull { it.stream == stream }?.packetsReceived ?: 0

private fun mediaLines(signal: WebRtcSignal): List<String> =
    signal.payload.decodeToString().lineSequence().filter { it.startsWith("m=") }.map { it.substringBefore(' ') }.toList()

/** A synthetic video track of the role [trackId], capturing nothing: negotiation alone carries its id. */
private class SyntheticVideo(factory: PeerConnectionFactory, trackId: String) {
    private val source = CustomVideoSource()
    val track = JvmVideoTrack(factory.createVideoTrack(trackId, source), onDispose = {})

    fun dispose() = source.dispose()
}
