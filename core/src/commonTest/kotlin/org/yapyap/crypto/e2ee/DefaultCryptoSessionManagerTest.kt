package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class DefaultCryptoSessionManagerTest {

    private val clock = FakeClock(epochSeconds(100_000L))
    private val peers = CryptoPeers(clock = clock)
    private val crypto = peers.crypto
    private val codec = testCryptoWireCodec()

    /** Sessions that go idle, and are pruned once superseded, after a minute. */
    private val shortLived = CryptoSessionConfig(
        canonicalIdleSupersede = 60.seconds,
        supersededSessionRetention = 60.seconds,
    )

    /** Superseded sessions are pruned after a minute, idle ones only after a day. */
    private val shortRetention = CryptoSessionConfig(
        canonicalIdleSupersede = 24.hours,
        supersededSessionRetention = 60.seconds,
    )

    @AfterTest
    fun closePeers() = peers.close()

    @Test
    fun firstMessage_aliceToBob_bobDecrypts() = runTest {
        val (alice, bob) = peers.pair()

        val frameBytes = alice.send(bob, "hello bob")
        val frame = frameOf(frameBytes)
        assertNotNull(frame.outerHandshake)
        assertContentEquals(frame.outerHandshake.ephemeralPublicKey, frame.ratchet.dhPublicKey)

        assertContentEquals("hello bob".encodeToByteArray(), bob.receive(alice, frameBytes))
    }

    @Test
    fun bidirectional_afterPersistedRoundTrip() = runTest {
        val (alice, bob) = peers.pair()

        assertDelivered(alice, bob, "1")
        assertDelivered(bob, alice, "2")
        assertDelivered(alice, bob, "3")
    }

    @Test
    fun outOfOrderDecrypt_works() = runTest {
        val (alice, bob) = peers.pair()
        assertDelivered(alice, bob, "start")

        val m0 = alice.send(bob, "m0")
        alice.send(bob, "m1")
        val m2 = alice.send(bob, "m2")

        assertContentEquals("m2".encodeToByteArray(), bob.receive(alice, m2))
        assertContentEquals("m0".encodeToByteArray(), bob.receive(alice, m0))
    }

    @Test
    fun simultaneousInit_bothDecryptAndContinue() = runTest {
        val (alice, bob) = peers.pair()
        val (lower, higher) = listOf(alice, bob).sortedBy { it.id.id }

        val fromAlice = alice.send(bob, "from alice")
        val fromBob = bob.send(alice, "from bob")
        assertNotNull(frameOf(fromAlice).outerHandshake)
        assertNotNull(frameOf(fromBob).outerHandshake)

        assertContentEquals("from alice".encodeToByteArray(), bob.receive(alice, fromAlice))
        assertContentEquals("from bob".encodeToByteArray(), alice.receive(bob, fromBob))

        assertEquals(SessionRole.RESPONDER, lower.canonical(higher)!!.meta.role)
        assertEquals(SessionRole.INITIATOR, higher.canonical(lower)!!.meta.role)
        val lowerLost = lower.sessions(higher).single { it.meta.role == SessionRole.INITIATOR }
        val higherLost = higher.sessions(lower).single { it.meta.role == SessionRole.RESPONDER }
        for (lost in listOf(lowerLost, higherLost)) {
            assertEquals(SessionStatus.SUPERSEDED, lost.meta.status)
            assertFalse(lost.canonical)
        }

        assertDelivered(higher, lower, "10")
        assertDelivered(lower, higher, "11")
    }

    @Test
    fun initiatorEphemeralPrivateKey_notPersistedAfterBootstrap() = runTest {
        val (alice, bob) = peers.pair()

        alice.send(bob)
        val firstSession = alice.canonical(bob)!!
        assertNull(firstSession.meta.initiatorEphemeralPrivateKey)
        assertNotNull(firstSession.meta.initiatorEphemeralPublicKey)

        firstRoundTrip(alice, bob)

        assertNull(alice.sessions(bob).single().meta.initiatorEphemeralPrivateKey)
    }

    @Test
    fun firstMessageLost_secondMessageStillCarriesHandshake() = runTest {
        val (alice, bob) = peers.pair()

        alice.send(bob, "lost")
        val second = alice.send(bob, "delivered")

        assertNotNull(frameOf(second).outerHandshake)
        assertContentEquals("delivered".encodeToByteArray(), bob.receive(alice, second))
    }

    @Test
    fun message2ArrivesBeforeMessage1_bobBootstrapFromSecond() = runTest {
        val (alice, bob) = peers.pair()

        val m0 = alice.send(bob, "m0")
        alice.send(bob, "m1")
        val m2 = alice.send(bob, "m2")
        assertNotNull(frameOf(m2).outerHandshake)

        assertContentEquals("m2".encodeToByteArray(), bob.receive(alice, m2))
        assertContentEquals("m0".encodeToByteArray(), bob.receive(alice, m0))
    }

    @Test
    fun stopsAttachingHandshake_afterPeerReply() = runTest {
        val (alice, bob) = peers.pair()

        val first = alice.send(bob)
        assertNotNull(frameOf(first).outerHandshake)
        bob.receive(alice, first)
        alice.receive(bob, bob.send(alice))

        val followUp = alice.send(bob, "follow up")
        assertNull(frameOf(followUp).outerHandshake)
        assertContentEquals("follow up".encodeToByteArray(), bob.receive(alice, followUp))
    }

    @Test
    fun bobDecrypt_establishesCanonicalResponderSession() = runTest {
        val (alice, bob) = peers.pair()

        bob.receive(alice, alice.send(bob))

        val canonical = assertNotNull(bob.canonical(alice))
        assertTrue(canonical.canonical)
        assertEquals(SessionRole.RESPONDER, canonical.meta.role)
        assertEquals(1, bob.sessions(alice).size)
    }

    @Test
    fun tamperedBootstrapMessage_leavesNoPersistedSession() = runTest {
        val (alice, bob) = peers.pair()
        val decoded = frameOf(alice.send(bob))
        val body = decoded.ratchet.body.copyOf().also { if (it.isNotEmpty()) it[0] = (it[0] + 1).toByte() }
        val tampered = codec.encode(decoded.copy(ratchet = decoded.ratchet.copy(body = body)))

        assertFailsWith<Exception> { bob.receive(alice, tampered) }

        assertEquals(0, bob.sessions(alice).size)
        assertNull(bob.canonical(alice))
    }

    @Test
    fun bootstrap_fourDhHandshake_rejectedWithHandshakeMismatch() = runTest {
        val (alice, bob) = peers.pair()
        val decoded = frameOf(alice.send(bob))
        val handshake = assertNotNull(decoded.outerHandshake)
        val fourDh = codec.encode(decoded.copy(outerHandshake = handshake.copy(mode = X3dhMode.FOUR_DH)))

        assertFailsWith<CryptoSessionException.HandshakeMismatch> { bob.receive(alice, fourDh) }

        assertTrue(bob.sessions(alice).isEmpty())
    }

    @Test
    fun bobEncrypt_reusesResponderSessionWithoutDuplicateInitiator() = runTest {
        val (alice, bob) = peers.pair()
        bob.receive(alice, alice.send(bob))

        bob.send(alice)

        val session = bob.sessions(alice).single()
        assertEquals(SessionRole.RESPONDER, session.meta.role)
        assertTrue(session.canonical)
    }

    @Test
    fun encrypt_skipsSupersededCanonicalSession() = runTest {
        val (alice, bob) = peers.pair()
        alice.send(bob)
        alice.supersede(bob, SessionRole.INITIATOR, 1, at = 99_950L)
        assertNull(alice.canonical(bob))

        val second = frameOf(alice.send(bob))

        assertNotNull(second.outerHandshake)
        assertEquals(2, second.sessionGeneration)
        assertEquals(2, alice.sessions(bob).size)
        assertEquals(SessionStatus.SUPERSEDED, alice.session(bob, generation = 1).meta.status)
        val active = assertNotNull(alice.canonical(bob))
        assertEquals(SessionStatus.ACTIVE, active.meta.status)
        assertEquals(SessionRole.INITIATOR, active.meta.role)
    }

    @Test
    fun peerMaintenance_idleCanonicalSupersededAfterEncrypt() = runTest {
        val (alice, bob) = peers.pair(shortLived)
        alice.send(bob)
        backdateSession(alice, bob)

        alice.maintain()

        assertNull(alice.canonical(bob))
        assertEquals(SessionStatus.SUPERSEDED, alice.sessions(bob).single().meta.status)
    }

    @Test
    fun peerMaintenance_prunesStaleSupersededRow() = runTest {
        val (alice, bob) = peers.pair(shortRetention)
        alice.send(bob)
        val initiator = alice.canonical(bob)!!
        alice.store.save(
            initiator.copy(
                meta = initiator.meta.copy(
                    role = SessionRole.RESPONDER,
                    status = SessionStatus.SUPERSEDED,
                    updatedAt = epochSeconds(0L),
                ),
                canonical = false,
            ),
        )
        assertEquals(2, alice.sessions(bob).size)

        alice.maintain()

        assertEquals(1, alice.sessions(bob).size)
        assertEquals(SessionRole.INITIATOR, alice.canonical(bob)!!.meta.role)
    }

    @Test
    fun supersededSession_stillDecryptsLateGen1Message() = runTest {
        val (alice, bob) = peers.pair(shortLived)
        bob.receive(alice, alice.send(bob))
        val lateFromBob = bob.send(alice, "late")
        assertEquals(1, frameOf(lateFromBob).sessionGeneration)

        supersedeByIdleness(alice, bob)
        val reset = alice.send(bob)
        assertEquals(2, frameOf(reset).sessionGeneration)
        bob.receive(alice, reset)

        assertContentEquals("late".encodeToByteArray(), alice.receive(bob, lateFromBob))
        assertEquals(SessionStatus.SUPERSEDED, alice.session(bob, generation = 1).meta.status)
    }

    @Test
    fun idleSupersede_newGenerationHandshakeRoundTrip() = runTest {
        val (alice, bob) = peers.pair(shortLived)
        bob.receive(alice, alice.send(bob))
        supersedeByIdleness(alice, bob)

        val reset = alice.send(bob)
        assertEquals(2, frameOf(reset).sessionGeneration)
        assertNotNull(frameOf(reset).outerHandshake)
        bob.receive(alice, reset)
        assertDelivered(bob, alice, "reply")

        assertEquals(2, alice.sessions(bob).size)
        assertEquals(SessionStatus.SUPERSEDED, alice.session(bob, generation = 1).meta.status)
        assertEquals(2, alice.canonical(bob)!!.meta.sessionGeneration)
    }

    @Test
    fun inboundGenerationReset_deferredUntilDecryptSucceeds() = runTest {
        val (alice, bob) = peers.pair(shortLived)
        bob.receive(alice, alice.send(bob))
        supersedeByIdleness(alice, bob)

        val reset = alice.send(bob, "reset")
        val resetDecoded = frameOf(reset)
        assertEquals(2, resetDecoded.sessionGeneration)
        val body = resetDecoded.ratchet.body.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 0xff).toByte()
        }
        val tampered = codec.encode(resetDecoded.copy(ratchet = resetDecoded.ratchet.copy(body = body)))

        assertFailsWith<Exception> { bob.receive(alice, tampered) }

        val kept = assertNotNull(bob.canonical(alice))
        assertEquals(1, kept.meta.sessionGeneration)
        assertEquals(SessionStatus.ACTIVE, kept.meta.status)
        assertContentEquals("reset".encodeToByteArray(), bob.receive(alice, reset))
        assertEquals(SessionStatus.SUPERSEDED, bob.session(alice, generation = 1).meta.status)
        assertEquals(2, bob.canonical(alice)!!.meta.sessionGeneration)
    }

    @Test
    fun peerMaintenance_pruneRespectsRetention_perGeneration() = runTest {
        val (alice, bob) = peers.pair(shortRetention)
        val gen1 = CryptoSessionRecord(
            peerDeviceId = bob.id,
            canonical = false,
            ratchetState = sampleRatchetState(),
            meta = CryptoSessionMeta(
                role = SessionRole.INITIATOR,
                x3dhMode = X3dhMode.THREE_DH,
                handshakeSpkId = "spk",
                status = SessionStatus.SUPERSEDED,
                sessionGeneration = 1,
                createdAt = epochSeconds(0L),
                updatedAt = epochSeconds(0L),
            ),
        )
        val gen2 = gen1.copy(meta = gen1.meta.copy(sessionGeneration = 2, updatedAt = epochSeconds(99_950L)))
        val active = gen1.copy(
            meta = gen1.meta.copy(
                status = SessionStatus.ACTIVE,
                sessionGeneration = 3,
                updatedAt = epochSeconds(100_000L),
            ),
            canonical = true,
        )
        listOf(gen1, gen2, active).forEach { alice.store.save(it) }

        alice.maintain(bob)

        assertEquals(listOf(2, 3), alice.sessions(bob).map { it.meta.sessionGeneration }.sorted())
    }

    @Test
    fun firstContact_isThreeDh_andTheReplyCarriesAnOfferTheInitiatorStores() = runTest {
        val (alice, bob) = peers.pair()

        val firstBytes = alice.send(bob)
        val first = frameOf(firstBytes)
        assertEquals(X3dhMode.THREE_DH, first.outerHandshake?.mode)
        assertNull(first.outerHandshake?.oneTimePreKeyId)
        bob.receive(alice, firstBytes)
        assertEquals(alice.reservedFor(bob.id), bob.offerFrom(alice.id)?.id)
        assertNull(alice.offerFrom(bob.id))

        alice.receive(bob, bob.send(alice))

        val offered = assertNotNull(alice.offerFrom(bob.id))
        assertEquals(bob.reservedFor(alice.id), offered.id)
        assertEquals(crypto.oneTimePreKeyIdFromPublicKey(offered.publicKey), offered.id)
    }

    @Test
    fun encrypt_repeatedMessagesToAPeer_offerTheSameReservedKey() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        val firstOffer = bob.offerFrom(alice.id)

        bob.receive(alice, alice.send(bob))

        assertEquals(firstOffer, bob.offerFrom(alice.id))
        assertEquals(1, alice.oneTimePreKeys.ids().size)
    }

    @Test
    fun encrypt_afterSupersede_bootstrapsFourDhOnThePeersOffer_andThePeerConsumesTheKey() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        val offeredKey = assertNotNull(alice.offerFrom(bob.id)).id
        alice.supersede(bob, SessionRole.INITIATOR, 1)

        val bytes = alice.send(bob, "after supersede")

        val frame = frameOf(bytes)
        assertEquals(2, frame.sessionGeneration)
        assertEquals(X3dhMode.FOUR_DH, frame.outerHandshake?.mode)
        assertEquals(offeredKey.value, frame.outerHandshake?.oneTimePreKeyId)
        assertNull(alice.offerFrom(bob.id))
        assertContentEquals("after supersede".encodeToByteArray(), bob.receive(alice, bytes))
        assertNull(bob.statusOf(offeredKey))
        assertFalse(bob.holdsPrivateKey(offeredKey))

        alice.receive(bob, bob.send(alice))
        val nextOffer = assertNotNull(alice.offerFrom(bob.id))
        assertNotEquals(offeredKey, nextOffer.id)
        assertEquals(nextOffer.id, bob.reservedFor(alice.id))
    }

    @Test
    fun decrypt_duplicateFourDhFirstFlight_isReplayNotUnknownOneTimePreKey() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        val bytes = alice.send(bob)
        assertEquals(X3dhMode.FOUR_DH, frameOf(bytes).outerHandshake?.mode)
        bob.receive(alice, bytes)

        assertFailsWith<CryptoSessionException.Replay> { bob.receive(alice, bytes) }
    }

    @Test
    fun decrypt_fourDhNamingAKeyReservedForAnotherDevice_throwsUnknownOneTimePreKey() = runTest {
        val (alice, bob) = peers.pair()
        val carol = PeerId("carol-device")
        bob.addPeerRow(carol)
        val reservedForCarol = bob.oneTimePreKeys.offerFor(carol)
        alice.peerOneTimePreKeys.store(bob.id, reservedForCarol)
        val bytes = alice.send(bob)
        assertEquals(X3dhMode.FOUR_DH, frameOf(bytes).outerHandshake?.mode)

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> { bob.receive(alice, bytes) }

        assertEquals(OpkStatus.RESERVED, bob.statusOf(reservedForCarol.id))
        assertTrue(bob.sessions(alice).isEmpty())
    }

    @Test
    fun decrypt_fourDhNamingAnUnknownKey_throwsUnknownOneTimePreKey() = runTest {
        val (alice, bob) = peers.pair()
        val stranger = crypto.generateEncryptionKeyPair()
        alice.peerOneTimePreKeys.store(
            bob.id,
            OpkOffer(crypto.oneTimePreKeyIdFromPublicKey(stranger.publicKey), stranger.publicKey),
        )
        val bytes = alice.send(bob)

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> { bob.receive(alice, bytes) }

        assertTrue(bob.sessions(alice).isEmpty())
    }

    @Test
    fun decrypt_offerDifferentFromTheKeyAnUnrepliedFourDhSessionUsed_supersedesItAndTheNextMessageUsesTheNewKey() = runTest {
        val (alice, bob) = peers.pair()
        firstRoundTrip(alice, bob)
        val lostKey = assertNotNull(alice.offerFrom(bob.id)).id
        alice.supersede(bob, SessionRole.INITIATOR, 1)
        val unreplied = frameOf(alice.send(bob))
        assertEquals(lostKey.value, unreplied.outerHandshake?.oneTimePreKeyId)
        bob.loseOneTimePreKey(lostKey)

        alice.receive(bob, bob.send(alice))

        val replacement = assertNotNull(alice.offerFrom(bob.id))
        assertNotEquals(lostKey, replacement.id)
        assertEquals(SessionStatus.SUPERSEDED, alice.session(bob, generation = 2).meta.status)
        val nextBytes = alice.send(bob, "next")
        val next = frameOf(nextBytes)
        assertEquals(3, next.sessionGeneration)
        assertEquals(X3dhMode.FOUR_DH, next.outerHandshake?.mode)
        assertEquals(replacement.id.value, next.outerHandshake?.oneTimePreKeyId)
        assertContentEquals("next".encodeToByteArray(), bob.receive(alice, nextBytes))
    }

    @Test
    fun decrypt_offerWhoseIdDoesNotDeriveFromItsKey_isIgnored() = runTest {
        val alicePeer = peers.identity("alice")
        val bobPeer = peers.identity("bob")
        val alice = peers.device(alicePeer, bobPeer)
        val bob = peers.device(bobPeer, alicePeer, oneTimePreKeys = { ForgedOfferOneTimePreKeyStore(it, crypto) })

        firstRoundTrip(alice, bob)

        assertNull(alice.offerFrom(bob.id))
    }

    @Test
    fun encrypt_unrepliedSessionAfterPeerRotatedSpk_bootstrapsNextGenerationOnTheNewSpk() = runTest {
        val (alice, bob, bobRotated) = pairWithRotatingBob()

        val first = frameOf(alice.send(bob))
        assertEquals("spk-bob", first.outerHandshake?.signedPreKeyId)

        alice.identities.setRecord(bobRotated.device)
        val secondBytes = alice.send(bob, "second")
        val second = frameOf(secondBytes)

        assertEquals(2, second.sessionGeneration)
        assertEquals(bobRotated.signedPreKey.id.value, second.outerHandshake?.signedPreKeyId)
        assertEquals(SessionStatus.SUPERSEDED, alice.session(bob, generation = 1).meta.status)
        assertEquals(2, alice.canonical(bob)?.meta?.sessionGeneration)
        assertContentEquals("second".encodeToByteArray(), bob.receive(alice, secondBytes))
    }

    @Test
    fun encrypt_unrepliedSessionAfterPeerRotatedSpk_peerHoldingBothKeysOpensTheFirstFlightToo() = runTest {
        val (alice, bob, bobRotated) = pairWithRotatingBob()
        val first = alice.send(bob, "first")
        alice.identities.setRecord(bobRotated.device)
        val second = alice.send(bob, "second")
        assertEquals(2, frameOf(second).sessionGeneration)

        assertContentEquals("first".encodeToByteArray(), bob.receive(alice, first))
        assertContentEquals("second".encodeToByteArray(), bob.receive(alice, second))
    }

    @Test
    fun encrypt_sessionThatAlreadyGotAReply_isNotResetWhenThePeerRotatesSpk() = runTest {
        val (alice, bob, bobRotated) = pairWithRotatingBob()
        firstRoundTrip(alice, bob)

        alice.identities.setRecord(bobRotated.device)
        val followUp = frameOf(alice.send(bob))

        assertEquals(1, followUp.sessionGeneration)
        assertNull(followUp.outerHandshake)
        assertEquals(1, alice.sessions(bob).size)
    }

    @Test
    fun encrypt_unrepliedSessionWithUnchangedPeerSpk_keepsItsGeneration() = runTest {
        val (alice, bob) = peers.pair()

        alice.send(bob)
        val second = frameOf(alice.send(bob))

        assertEquals(1, second.sessionGeneration)
        assertEquals(1, alice.sessions(bob).size)
    }

    @Test
    fun decrypt_handshakeNamesASpkTheResponderNoLongerHolds_throwsUnknownSignedPreKey() = runTest {
        val alicePeer = peers.identity("alice")
        val bobPeer = peers.identity("bob")
        val alice = peers.device(alicePeer, bobPeer)
        val bob = peers.device(rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated"), alicePeer)

        val frame = alice.send(bob)

        assertFailsWith<CryptoSessionException.UnknownSignedPreKey> { bob.receive(alice, frame) }
        assertEquals(emptyList(), bob.sessions(alice))
    }

    /** Alice, who knows Bob by the record from before the rotation; Bob, who holds both signed prekeys; the new one. */
    private suspend fun pairWithRotatingBob(): Triple<CryptoDevice, CryptoDevice, TestPeerIdentity> {
        val alicePeer = peers.identity("alice")
        val bobPeer = peers.identity("bob")
        val rotated = rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated")
        val alice = peers.device(alicePeer, bobPeer)
        val bob = peers.device(rotated, alicePeer, alsoHolds = listOf(bobPeer.signedPreKey))
        return Triple(alice, bob, rotated)
    }

    private fun frameOf(bytes: ByteArray): SessionWireFrame = codec.decodeSessionWireFrame(bytes)

    private suspend fun assertDelivered(from: CryptoDevice, to: CryptoDevice, text: String) =
        assertContentEquals(text.encodeToByteArray(), to.receive(from, from.send(to, text)))

    private suspend fun firstRoundTrip(alice: CryptoDevice, bob: CryptoDevice) {
        bob.receive(alice, alice.send(bob))
        alice.receive(bob, bob.send(alice))
    }

    /** Makes [device]'s canonical session with [peer] look untouched since the beginning of time. */
    private suspend fun backdateSession(device: CryptoDevice, peer: CryptoDevice) {
        val session = device.canonical(peer)!!
        device.store.save(session.copy(meta = session.meta.copy(updatedAt = epochSeconds(0L))))
    }

    private suspend fun supersedeByIdleness(device: CryptoDevice, peer: CryptoDevice) {
        backdateSession(device, peer)
        device.maintain(peer)
        assertNull(device.canonical(peer))
    }

    private fun sampleRatchetState(): RatchetSessionState =
        RatchetSessionState(
            rootKey = byteArrayOf(0x10),
            sendChainKey = byteArrayOf(0x20),
            recvChainKey = null,
            sendMessageNumber = 1,
            recvMessageNumber = 0,
            previousSendChainLength = 0,
            localDhPrivateKey = byteArrayOf(0x30),
            localDhPublicKey = byteArrayOf(0x31),
            remoteDhPublicKey = byteArrayOf(0x32),
            skippedMessageKeys = emptyMap(),
        )
}

/** Reserves keys like [real] but offers an id that does not derive from the offered public key. */
private class ForgedOfferOneTimePreKeyStore(
    private val real: OneTimePreKeyStore,
    private val crypto: CryptoProvider,
) : OneTimePreKeyStore by real {
    override suspend fun offerFor(peerDeviceId: PeerId): OpkOffer {
        val offer = real.offerFor(peerDeviceId)
        return OpkOffer(offer.id, crypto.generateEncryptionKeyPair().publicKey)
    }
}
