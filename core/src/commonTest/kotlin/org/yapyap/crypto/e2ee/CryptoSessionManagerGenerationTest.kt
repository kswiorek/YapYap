package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CryptoSessionManagerGenerationTest {

    private val peers = CryptoPeers()
    private val codec = testCryptoWireCodec()

    @AfterTest
    fun closePeers() = peers.close()

    private suspend fun assertConversationFlows(a: CryptoDevice, b: CryptoDevice) {
        assertContentEquals("a-to-b".encodeToByteArray(), b.receive(a, a.send(b, "a-to-b")))
        assertContentEquals("b-to-a".encodeToByteArray(), a.receive(b, b.send(a, "b-to-a")))
        assertContentEquals("a-again".encodeToByteArray(), b.receive(a, a.send(b, "a-again")))
    }

    @Test
    fun simultaneousInit_generationsDiffer_bothKeepTheHigherOnes() = runTest {
        val (alice, bob) = peers.pair()
        repeat(2) { generation ->
            alice.send(bob)
            alice.supersede(bob, SessionRole.INITIATOR, generation + 1)
        }
        val fromAlice = alice.send(bob, "from alice")
        val fromBob = bob.send(alice, "from bob")
        assertEquals(3, codec.decodeSessionWireFrame(fromAlice).sessionGeneration)
        assertEquals(1, codec.decodeSessionWireFrame(fromBob).sessionGeneration)

        assertContentEquals("from alice".encodeToByteArray(), bob.receive(alice, fromAlice))
        assertContentEquals("from bob".encodeToByteArray(), alice.receive(bob, fromBob))

        assertEquals(SessionRole.INITIATOR, alice.canonical(bob)!!.meta.role)
        assertEquals(SessionRole.RESPONDER, bob.canonical(alice)!!.meta.role)
        assertConversationFlows(alice, bob)
        assertConversationFlows(bob, alice)
    }

    @Test
    fun decrypt_peerStartsANewSessionWhileOurInitiatorSessionIsEstablished_newResponderIsCanonicalAndOursIsSuperseded() = runTest {
        val (alice, bob) = peers.pair()
        bob.receive(alice, alice.send(bob))
        alice.receive(bob, bob.send(alice))
        assertEquals(SessionRole.INITIATOR, alice.canonical(bob)!!.meta.role)
        bob.supersede(alice, SessionRole.RESPONDER, 1)
        val restart = bob.send(alice, "restart")
        assertNotNull(codec.decodeSessionWireFrame(restart).outerHandshake)

        assertContentEquals("restart".encodeToByteArray(), alice.receive(bob, restart))

        val aliceSessions = alice.sessions(bob)
        val ours = aliceSessions.single { it.meta.role == SessionRole.INITIATOR }
        val theirs = aliceSessions.single { it.meta.role == SessionRole.RESPONDER }
        assertEquals(SessionStatus.SUPERSEDED, ours.meta.status)
        assertFalse(ours.canonical)
        assertEquals(SessionStatus.ACTIVE, theirs.meta.status)
        assertTrue(theirs.canonical)
        assertConversationFlows(alice, bob)
        assertConversationFlows(bob, alice)
    }

    @Test
    fun decrypt_newGenerationHandshake_supersedesLowerResponderSessions() = runTest {
        val (alice, bob) = peers.pair()
        bob.receive(alice, alice.send(bob))
        alice.supersede(bob, SessionRole.INITIATOR, 1)

        bob.receive(alice, alice.send(bob))

        val responders = bob.sessions(alice).filter { it.meta.role == SessionRole.RESPONDER }
        assertEquals(SessionStatus.SUPERSEDED, responders.single { it.meta.sessionGeneration == 1 }.meta.status)
        assertEquals(SessionStatus.ACTIVE, responders.single { it.meta.sessionGeneration == 2 }.meta.status)
        assertTrue(responders.single { it.meta.sessionGeneration == 2 }.canonical)
    }

    @Test
    fun decrypt_redeliveredFirstFlight_doesNotBootstrapAgain() = runTest {
        val (alice, bob) = peers.pair()
        val first = alice.send(bob)
        bob.receive(alice, first)

        val sessionsBefore = bob.sessions(alice).size
        assertFailsWith<CryptoSessionException.Replay> { bob.receive(alice, first) }

        assertEquals(sessionsBefore, bob.sessions(alice).size)
    }

    @Test
    fun encrypt_afterEarlierSessionsWerePruned_neverReusesAGeneration() = runTest {
        val (alice, bob) = peers.pair()
        alice.send(bob)
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        alice.store.deleteSession(bob.id, SessionRole.INITIATOR, 1)
        assertTrue(alice.sessions(bob).isEmpty())

        val frame = codec.decodeSessionWireFrame(alice.send(bob))

        assertEquals(2, frame.sessionGeneration)
    }
}
