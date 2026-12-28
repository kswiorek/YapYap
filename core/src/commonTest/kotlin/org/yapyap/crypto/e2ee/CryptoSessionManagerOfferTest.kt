package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.protocol.ByteWriter
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CryptoSessionManagerOfferTest {

    private val peers = CryptoPeers()
    private val crypto = peers.crypto
    private val codec = testCryptoWireCodec()

    @AfterTest
    fun closePeers() = peers.close()

    private fun frameOf(bytes: ByteArray): SessionWireFrame = codec.decodeSessionWireFrame(bytes)

    private suspend fun firstRoundTrip(alice: CryptoDevice, bob: CryptoDevice) {
        bob.receive(alice, alice.send(bob))
        alice.receive(bob, bob.send(alice))
    }

    @Test
    fun decrypt_redeliveredCopyOfAConsumedOffer_doesNotMakeTheNextBootstrapUseIt() = runTest {
        val alicePeer = peers.identity("alice")
        val bobPeer = peers.identity("bob")
        val bobRotated = rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated")
        val alice = peers.device(alicePeer, bobPeer)
        val bob = peers.device(bobRotated, alicePeer, alsoHolds = listOf(bobPeer.signedPreKey))
        firstRoundTrip(alice, bob)
        val consumedOffer = assertNotNull(alice.offerFrom(bob.id))
        val inFlightCopy = bob.send(alice, "copy")
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        val fourDh = frameOf(alice.send(bob))
        assertEquals(consumedOffer.id.value, fourDh.outerHandshake?.oneTimePreKeyId)

        alice.receive(bob, inFlightCopy)
        alice.identities.setRecord(bobRotated.device)
        val resetBytes = alice.send(bob, "after reset")

        val reset = frameOf(resetBytes)
        assertEquals(3, reset.sessionGeneration)
        assertEquals(X3dhMode.THREE_DH, reset.outerHandshake?.mode)
        assertNull(reset.outerHandshake?.oneTimePreKeyId)
        assertNull(alice.offerFrom(bob.id))
        assertContentEquals("after reset".encodeToByteArray(), bob.receive(alice, resetBytes))
    }

    @Test
    fun decrypt_offerAlreadyTaken_isNotStoredAgain() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        alice.send(bob)
        assertNull(alice.offerFrom(bob.id))
        val storesBefore = alice.peerOneTimePreKeys.storeCount

        alice.receive(bob, bob.send(alice))

        assertEquals(storesBefore, alice.peerOneTimePreKeys.storeCount)
        assertNull(alice.offerFrom(bob.id))
    }

    @Test
    fun decrypt_lateOlderOffer_doesNotSupersedeAGoodUnrepliedFourDhSession() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        val olderOffer = assertNotNull(alice.offerFrom(bob.id))
        val lateFrame = bob.send(alice, "late")
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        bob.receive(alice, alice.send(bob))
        alice.receive(bob, bob.send(alice))
        val currentOffer = assertNotNull(alice.offerFrom(bob.id))
        assertTrue(currentOffer.id != olderOffer.id)
        alice.supersede(bob, SessionRole.INITIATOR, 2, at = 2)
        val unreplied = alice.send(bob, "unreplied")
        assertEquals(currentOffer.id.value, frameOf(unreplied).outerHandshake?.oneTimePreKeyId)

        assertContentEquals("late".encodeToByteArray(), alice.receive(bob, lateFrame))

        val session = alice.session(bob, generation = 3)
        assertEquals(SessionStatus.ACTIVE, session.meta.status)
        assertTrue(session.canonical)
        assertNull(alice.offerFrom(bob.id))
        assertContentEquals("unreplied".encodeToByteArray(), bob.receive(alice, unreplied))
    }

    @Test
    fun decrypt_unchangedOffer_readsLessFromTheSessionStoreThanANewOffer() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        val unchanged = bob.send(alice)
        val storesBefore = alice.peerOneTimePreKeys.storeCount
        val loadsBeforeUnchanged = alice.store.loadCount

        alice.receive(bob, unchanged)

        val unchangedLoads = alice.store.loadCount - loadsBeforeUnchanged
        assertEquals(storesBefore, alice.peerOneTimePreKeys.storeCount)
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        bob.receive(alice, alice.send(bob))
        val fresh = bob.send(alice)
        val loadsBeforeNew = alice.store.loadCount

        alice.receive(bob, fresh)

        assertEquals(storesBefore + 1, alice.peerOneTimePreKeys.storeCount)
        assertTrue(alice.store.loadCount - loadsBeforeNew > unchangedLoads)
    }

    @Test
    fun decrypt_innerFrameWithAnUnusableOffer_deliversTheMessageAndStoresNoOffer() = runTest {
        val (alice, bob) = peers.pair()
        bob.receive(alice, alice.send(bob))
        val bobSession = bob.canonical(alice)!!
        val ratchet = DoubleRatchetSession.fromState(crypto, bobSession.ratchetState)
        val inner = ByteWriter(64).apply {
            writeByte(1)
            writeByteArray("payload".encodeToByteArray(), 1024)
            writeByteArray("  ".encodeToByteArray(), 128)
            writeByteArray(ByteArray(0), 128)
        }.toByteArray()
        val frame = codec.encode(
            SessionWireFrame(
                sessionGeneration = bobSession.meta.sessionGeneration,
                outerHandshake = null,
                ratchet = ratchet.encrypt(inner),
            ),
        )

        assertContentEquals("payload".encodeToByteArray(), alice.receive(bob, frame))
        assertNull(alice.offerFrom(bob.id))
        assertEquals(0, alice.peerOneTimePreKeys.storeCount)
    }
}
