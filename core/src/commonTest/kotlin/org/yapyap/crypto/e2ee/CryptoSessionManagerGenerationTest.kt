package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CryptoSessionManagerGenerationTest {

    private val crypto = DefaultCryptoProvider()
    private val codec = testCryptoWireCodec()

    private suspend fun aliceAndBob(): Pair<ManagerSide, ManagerSide> {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        return managerSide(crypto, alicePeer, bobPeer) to managerSide(crypto, bobPeer, alicePeer)
    }

    private suspend fun assertConversationFlows(a: ManagerSide, b: ManagerSide) {
        assertContentEquals("a-to-b".encodeToByteArray(), b.receive(a, a.send(b, "a-to-b")))
        assertContentEquals("b-to-a".encodeToByteArray(), a.receive(b, b.send(a, "b-to-a")))
        assertContentEquals("a-again".encodeToByteArray(), b.receive(a, a.send(b, "a-again")))
    }

    @Test
    fun simultaneousInit_peerHandshakeGenerationBelowOurInitiatorGeneration_bothBootstrapAndConverge() = runTest {
        val (alice, bob) = aliceAndBob()
        repeat(2) { generation ->
            alice.send(bob)
            alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, generation + 1, epochSeconds(1))
        }
        val fromAlice = alice.send(bob, "from alice")
        val fromBob = bob.send(alice, "from bob")
        assertEquals(3, codec.decodeSessionWireFrame(fromAlice).sessionGeneration)
        assertEquals(1, codec.decodeSessionWireFrame(fromBob).sessionGeneration)

        assertContentEquals("from alice".encodeToByteArray(), bob.receive(alice, fromAlice))
        assertContentEquals("from bob".encodeToByteArray(), alice.receive(bob, fromBob))

        val aliceIsLower = alice.id.id < bob.id.id
        val lower = if (aliceIsLower) alice else bob
        val higher = if (aliceIsLower) bob else alice
        assertEquals(SessionRole.RESPONDER, lower.store.loadActiveCanonical(higher.id)!!.meta.role)
        assertEquals(SessionRole.INITIATOR, higher.store.loadActiveCanonical(lower.id)!!.meta.role)
        assertConversationFlows(alice, bob)
        assertConversationFlows(bob, alice)
    }

    @Test
    fun decrypt_peerStartsANewSessionWhileOurInitiatorSessionIsEstablished_newResponderIsCanonicalAndOursIsSuperseded() = runTest {
        val (alice, bob) = aliceAndBob()
        bob.receive(alice, alice.send(bob))
        alice.receive(bob, bob.send(alice))
        assertEquals(SessionRole.INITIATOR, alice.store.loadActiveCanonical(bob.id)!!.meta.role)
        bob.store.markSuperseded(alice.id, SessionRole.RESPONDER, 1, epochSeconds(1))
        val restart = bob.send(alice, "restart")
        assertNotNull(codec.decodeSessionWireFrame(restart).outerHandshake)

        assertContentEquals("restart".encodeToByteArray(), alice.receive(bob, restart))

        val aliceSessions = alice.store.loadSessions(bob.id)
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
        val (alice, bob) = aliceAndBob()
        bob.receive(alice, alice.send(bob))
        alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, 1, epochSeconds(1))

        bob.receive(alice, alice.send(bob))

        val responders = bob.store.loadSessions(alice.id).filter { it.meta.role == SessionRole.RESPONDER }
        assertEquals(SessionStatus.SUPERSEDED, responders.single { it.meta.sessionGeneration == 1 }.meta.status)
        assertEquals(SessionStatus.ACTIVE, responders.single { it.meta.sessionGeneration == 2 }.meta.status)
        assertTrue(responders.single { it.meta.sessionGeneration == 2 }.canonical)
    }

    @Test
    fun decrypt_redeliveredFirstFlight_doesNotBootstrapAgain() = runTest {
        val (alice, bob) = aliceAndBob()
        val first = alice.send(bob)
        bob.receive(alice, first)

        val sessionsBefore = bob.store.loadSessions(alice.id).size
        runCatching { bob.receive(alice, first) }

        assertEquals(sessionsBefore, bob.store.loadSessions(alice.id).size)
    }

    @Test
    fun encrypt_afterEarlierSessionsWerePruned_neverReusesAGeneration() = runTest {
        val (alice, bob) = aliceAndBob()
        alice.send(bob)
        alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, 1, epochSeconds(1))
        alice.store.deleteSession(bob.id, SessionRole.INITIATOR, 1)
        assertTrue(alice.store.loadSessions(bob.id).isEmpty())

        val frame = codec.decodeSessionWireFrame(alice.send(bob))

        assertEquals(2, frame.sessionGeneration)
    }
}
