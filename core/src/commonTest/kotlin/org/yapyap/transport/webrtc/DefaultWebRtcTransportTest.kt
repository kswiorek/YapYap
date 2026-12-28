package org.yapyap.transport.webrtc

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import org.yapyap.protocol.PeerId
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import org.yapyap.transport.webrtc.types.WebRtcSessionEvent
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Backend events land in a per-peer last-known-state map: one peer's transitions never
 * clobber another's, terminal states are kept, and a late subscriber replays the
 * accurate current state rather than a stale global slot.
 */
class DefaultWebRtcTransportTest {

    private val self = PeerId("transport-self-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val peerA = PeerId("transport-peer-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    private val peerB = PeerId("transport-peer-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

    private suspend fun awaitPhase(
        transport: WebRtcTransport,
        peer: PeerId,
        phase: WebRtcSessionPhase,
    ): Map<PeerId, WebRtcSessionState> = transport.sessionStates.first { it[peer]?.phase == phase }

    @Test
    fun sessionEvents_mapToPerPeerStates() = webRtcTransportTest(self) { transport, backend ->
        assertTrue(transport.sessionStates.value.isEmpty())

        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connecting(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.NEGOTIATING)

        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CONNECTED)
    }

    @Test
    fun peerBEvents_doNotClobberPeerAState() = webRtcTransportTest(self) { transport, backend ->
        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CONNECTED)

        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Failed(peerB, "ice boom")))
        val states = awaitPhase(transport, peerB, WebRtcSessionPhase.FAILED)

        assertEquals(WebRtcSessionPhase.CONNECTED, states[peerA]?.phase)
        assertEquals("ice boom", states[peerB]?.reason)
    }

    @Test
    fun closed_isStoredAsTerminalState() = webRtcTransportTest(self) { transport, backend ->
        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CONNECTED)

        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Closed(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CLOSED)
    }

    @Test
    fun lateSubscriber_replaysAccurateCurrentState() = webRtcTransportTest(self) { transport, backend ->
        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CONNECTED)

        // A brand-new collection with no fresh emission in flight must still see it:
        // replay is ground truth, not a stale hazard.
        val replayed = transport.sessionStatesOf(peerA).first()
        assertEquals(WebRtcSessionPhase.CONNECTED, replayed.phase)
    }

    @Test
    fun sessionStatesOf_waitsForFreshTransition() = webRtcTransportTest(self) { transport, backend ->
        assertNull(transport.sessionStates.value[peerB])

        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            transport.sessionStatesOf(peerB).first { it.phase == WebRtcSessionPhase.CONNECTED }
        }
        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerB)))
        assertEquals(WebRtcSessionPhase.CONNECTED, waiter.await().phase)
    }

    @Test
    fun stop_clearsSessionStates() = webRtcTransportTest(self) { transport, backend ->
        assertTrue(backend.tryEmitSessionEvent(WebRtcSessionEvent.Connected(peerA)))
        awaitPhase(transport, peerA, WebRtcSessionPhase.CONNECTED)

        transport.stop()

        assertTrue(transport.sessionStates.value.isEmpty())
    }
}
