package org.yapyap.crypto.e2ee

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.maintenance.maintainPeerSessions
import org.yapyap.crypto.e2ee.manager.DefaultCryptoSessionManager
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.DoubleRatchetSession
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.e2ee.session.RatchetCiphertext
import org.yapyap.crypto.e2ee.session.RatchetInnerPlaintext
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.SessionWireFrame
import org.yapyap.crypto.e2ee.session.X3dhHandshake
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.e2ee.session.X3dhWireInfo
import org.yapyap.crypto.identity.PeerPreKeyBundle
import org.yapyap.crypto.primitives.CryptoProvider
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.CryptoSessionStore
import org.yapyap.crypto.store.OneTimePreKeyStore
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.epochSeconds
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

class SessionWireTypesTest {

    private val crypto = DefaultCryptoProvider()
    private val codec = testCryptoWireCodec()

    @Test
    fun sessionWireFrame_encodeDecode_roundTrip() = runTest {
        val ratchet = sampleRatchetCiphertext()
        val wire = X3dhWireInfo(
            ephemeralPublicKey = byteArrayOf(1, 2, 3),
            signedPreKeyId = "spk-1",
            mode = X3dhMode.THREE_DH,
        )
        val original = SessionWireFrame(
            outerHandshake = wire,
            ratchet = ratchet,
        )
        val decoded = codec.decodeSessionWireFrame(codec.encode(original))
        assertEquals(original.sessionGeneration, decoded.sessionGeneration)
        assertNotNull(decoded.outerHandshake)
        assertContentEquals(wire.ephemeralPublicKey, decoded.outerHandshake.ephemeralPublicKey)
        assertEquals(wire.sessionGeneration, decoded.outerHandshake.sessionGeneration)
        assertContentEquals(ratchet.body, decoded.ratchet.body)
    }

    @Test
    fun innerPlaintext_application_roundTrip() {
        val original = RatchetInnerPlaintext.Payload(byteArrayOf(9, 8, 7))
        val decoded = codec.decodeRatchetInnerPlaintext(codec.encode(original))
        require(decoded is RatchetInnerPlaintext.Payload)
        assertContentEquals(original.bytes, decoded.bytes)
    }

    private suspend fun sampleRatchetCiphertext(): RatchetCiphertext {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "test")
        val ekA = crypto.generateEncryptionKeyPair()
        val x3dh = X3dhHandshake(crypto)
        val initiator = x3dh.initiatorCompute3Dh(
            localIdentityKey = alicePeer.encryptionPrivateKey,
            remote = PeerPreKeyBundle(bobPeer.device.encryptionKey, bobPeer.signedPreKey.preKey),
            ephemeral = ekA,
        )
        val alice = DoubleRatchetSession.createInitiator(crypto, initiator.ratchetBootstrap)
        return alice.encrypt(byteArrayOf(1, 2, 3))
    }
}

class DefaultCryptoSessionManagerTest {

    private val crypto = DefaultCryptoProvider()
    private val codec = testCryptoWireCodec()

    @Test
    fun firstMessage_aliceToBob_bobDecrypts() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        val plaintext = "hello bob".encodeToByteArray()
        val frameBytes = alice.encryptMessage(
            bobPeer.device.deviceId,
            plaintext,
        )
        val frame = codec.decodeSessionWireFrame(frameBytes)
        assertNotNull(frame.outerHandshake)
        assertContentEquals(frame.outerHandshake.ephemeralPublicKey, frame.ratchet.dhPublicKey)

        val opened = bob.decryptMessage(alicePeer.device.deviceId, frameBytes)
        assertContentEquals(plaintext, opened)
    }

    @Test
    fun bidirectional_afterPersistedRoundTrip() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        val first = alice.encryptMessage(
            bobPeer.device.deviceId,
            byteArrayOf(1),
        )
        bob.decryptMessage(alicePeer.device.deviceId, first)

        val bobReply = bob.encryptMessage(
            alicePeer.device.deviceId,
            byteArrayOf(2),
        )
        val aliceOpened = alice.decryptMessage(bobPeer.device.deviceId, bobReply)
        assertContentEquals(byteArrayOf(2), aliceOpened)

        val aliceAgain = alice.encryptMessage(
            bobPeer.device.deviceId,
            byteArrayOf(3),
        )
        val bobOpened = bob.decryptMessage(alicePeer.device.deviceId, aliceAgain)
        assertContentEquals(byteArrayOf(3), bobOpened)
    }

    @Test
    fun outOfOrderDecrypt_works() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        bob.decryptMessage(
            alicePeer.device.deviceId,
            alice.encryptMessage(
                bobPeer.device.deviceId,
                byteArrayOf(0),
            ),
        )

        val m0 = alice.encryptMessage(
            bobPeer.device.deviceId,
            "m0".encodeToByteArray(),
        )
        alice.encryptMessage(
            bobPeer.device.deviceId,
            "m1".encodeToByteArray(),
        )
        val m2 = alice.encryptMessage(
            bobPeer.device.deviceId,
            "m2".encodeToByteArray(),
        )

        val opened2 = bob.decryptMessage(alicePeer.device.deviceId, m2)
        assertContentEquals("m2".encodeToByteArray(), opened2)

        val opened0 = bob.decryptMessage(alicePeer.device.deviceId, m0)
        assertContentEquals("m0".encodeToByteArray(), opened0)
    }

    @Test
    fun simultaneousInit_bothDecryptAndContinue() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val bobStore = MapBackedCryptoSessionStore()
        val alice = managerForPeer(
            crypto, alicePeer, bobPeer, aliceStore,
            clock = FakeClock(epochSeconds(100_000L)),
        )
        val bob = managerForPeer(crypto, bobPeer, alicePeer, bobStore)

        val aliceIsLower = alicePeer.device.deviceId.id < bobPeer.device.deviceId.id
        val lowerPeer = if (aliceIsLower) alicePeer else bobPeer
        val higherPeer = if (aliceIsLower) bobPeer else alicePeer
        val lower = if (aliceIsLower) alice else bob
        val higher = if (aliceIsLower) bob else alice
        val lowerStore = if (aliceIsLower) aliceStore else bobStore
        val higherStore = if (aliceIsLower) bobStore else aliceStore

        val fromAlice = "from alice".encodeToByteArray()
        val fromBob = "from bob".encodeToByteArray()
        val aliceFrame = alice.encryptMessage(bobPeer.device.deviceId, fromAlice)
        val bobFrame = bob.encryptMessage(alicePeer.device.deviceId, fromBob)
        assertNotNull(codec.decodeSessionWireFrame(aliceFrame).outerHandshake)
        assertNotNull(codec.decodeSessionWireFrame(bobFrame).outerHandshake)

        assertContentEquals(fromAlice, bob.decryptMessage(alicePeer.device.deviceId, aliceFrame))
        assertContentEquals(fromBob, alice.decryptMessage(bobPeer.device.deviceId, bobFrame))

        assertEquals(
            SessionRole.RESPONDER,
            lowerStore.loadActiveCanonical(higherPeer.device.deviceId)!!.meta.role,
        )
        assertEquals(
            SessionRole.INITIATOR,
            higherStore.loadActiveCanonical(lowerPeer.device.deviceId)!!.meta.role,
        )
        assertEquals(
            SessionStatus.SUPERSEDED,
            lowerStore.loadSessions(higherPeer.device.deviceId)
                .single { it.meta.role == SessionRole.INITIATOR }
                .meta.status,
        )
        assertEquals(
            SessionStatus.SUPERSEDED,
            higherStore.loadSessions(lowerPeer.device.deviceId)
                .single { it.meta.role == SessionRole.RESPONDER }
                .meta.status,
        )
        assertFalse(
            lowerStore.loadSessions(higherPeer.device.deviceId)
                .single { it.meta.role == SessionRole.INITIATOR }
                .canonical,
        )
        assertFalse(
            higherStore.loadSessions(lowerPeer.device.deviceId)
                .single { it.meta.role == SessionRole.RESPONDER }
                .canonical,
        )

        assertContentEquals(
            byteArrayOf(10),
            lower.decryptMessage(
                higherPeer.device.deviceId,
                higher.encryptMessage(lowerPeer.device.deviceId, byteArrayOf(10)),
            ),
        )
        assertContentEquals(
            byteArrayOf(11),
            higher.decryptMessage(
                lowerPeer.device.deviceId,
                lower.encryptMessage(higherPeer.device.deviceId, byteArrayOf(11)),
            ),
        )
    }

    @Test
    fun initiatorEphemeralPrivateKey_notPersistedAfterBootstrap() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val alice = managerForPeer(crypto, alicePeer, bobPeer, aliceStore)
        val bob = managerForPeer(
            crypto = crypto,
            local = bobPeer,
            peer = alicePeer,
            sessionStore = MapBackedCryptoSessionStore(),
        )

        alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        val firstSession = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        assertNull(firstSession.meta.initiatorEphemeralPrivateKey)
        assertNotNull(firstSession.meta.initiatorEphemeralPublicKey)

        establishInitiator(alice, bob, alicePeer, bobPeer)
        bob.let {
            alice.decryptMessage(
                bobPeer.device.deviceId,
                it.encryptMessage(alicePeer.device.deviceId, byteArrayOf(2)),
            )
        }
        val afterReply = aliceStore.loadSessions(bobPeer.device.deviceId).single()
        assertNull(afterReply.meta.initiatorEphemeralPrivateKey)
    }

    @Test
    fun firstMessageLost_secondMessageStillCarriesHandshake() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        alice.encryptMessage(bobPeer.device.deviceId, "lost".encodeToByteArray())

        val second = alice.encryptMessage(bobPeer.device.deviceId, "delivered".encodeToByteArray())
        assertNotNull(codec.decodeSessionWireFrame(second).outerHandshake)

        val opened = bob.decryptMessage(alicePeer.device.deviceId, second)
        assertContentEquals("delivered".encodeToByteArray(), opened)
    }

    @Test
    fun message2ArrivesBeforeMessage1_bobBootstrapFromSecond() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        val m0 = alice.encryptMessage(bobPeer.device.deviceId, "m0".encodeToByteArray())
        alice.encryptMessage(bobPeer.device.deviceId, "m1".encodeToByteArray())
        val m2 = alice.encryptMessage(bobPeer.device.deviceId, "m2".encodeToByteArray())
        assertNotNull(codec.decodeSessionWireFrame(m2).outerHandshake)

        val opened2 = bob.decryptMessage(alicePeer.device.deviceId, m2)
        assertContentEquals("m2".encodeToByteArray(), opened2)

        val opened0 = bob.decryptMessage(alicePeer.device.deviceId, m0)
        assertContentEquals("m0".encodeToByteArray(), opened0)
    }

    @Test
    fun stopsAttachingHandshake_afterPeerReply() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob =
            managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())

        val first = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        assertNotNull(codec.decodeSessionWireFrame(first).outerHandshake)

        bob.decryptMessage(alicePeer.device.deviceId, first)
        val bobReply = bob.encryptMessage(alicePeer.device.deviceId, byteArrayOf(2))
        alice.decryptMessage(bobPeer.device.deviceId, bobReply)

        val followUp = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(3))
        assertNull(codec.decodeSessionWireFrame(followUp).outerHandshake)

        val opened = bob.decryptMessage(alicePeer.device.deviceId, followUp)
        assertContentEquals(byteArrayOf(3), opened)
    }

    @Test
    fun bobDecrypt_establishesCanonicalResponderSession() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobStore = MapBackedCryptoSessionStore()
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob = managerForPeer(crypto, bobPeer, alicePeer, bobStore)

        bob.decryptMessage(
            alicePeer.device.deviceId,
            alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)),
        )

        val canonical = bobStore.loadActiveCanonical(alicePeer.device.deviceId)
        assertNotNull(canonical)
        assertTrue(canonical.canonical)
        assertEquals(SessionRole.RESPONDER, canonical.meta.role)
        assertEquals(1, bobStore.loadSessions(alicePeer.device.deviceId).size)
    }

    @Test
    fun tamperedBootstrapMessage_leavesNoPersistedSession() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobStore = MapBackedCryptoSessionStore()
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob = managerForPeer(crypto, bobPeer, alicePeer, bobStore)

        val frame = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        val decoded = codec.decodeSessionWireFrame(frame)
        val tampered = codec.encode(
            decoded.copy(
                ratchet = decoded.ratchet.copy(
                    body = decoded.ratchet.body.copyOf().also { if (it.isNotEmpty()) it[0] = (it[0] + 1).toByte() }),
            ),
        )

        assertFailsWith<Exception> {
            bob.decryptMessage(alicePeer.device.deviceId, tampered)
        }
        assertEquals(0, bobStore.loadSessions(alicePeer.device.deviceId).size)
        assertNull(bobStore.loadActiveCanonical(alicePeer.device.deviceId))
    }

    @Test
    fun bootstrap_fourDhHandshake_rejectedWithHandshakeMismatch() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobStore = MapBackedCryptoSessionStore()
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob = managerForPeer(crypto, bobPeer, alicePeer, bobStore)

        val decoded = codec.decodeSessionWireFrame(alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)))
        val handshake = assertNotNull(decoded.outerHandshake)
        val fourDh = codec.encode(
            decoded.copy(outerHandshake = handshake.copy(mode = X3dhMode.FOUR_DH)),
        )

        assertFailsWith<CryptoSessionException.HandshakeMismatch> {
            bob.decryptMessage(alicePeer.device.deviceId, fourDh)
        }
        assertTrue(bobStore.loadSessions(alicePeer.device.deviceId).isEmpty())
    }

    @Test
    fun bobEncrypt_reusesResponderSessionWithoutDuplicateInitiator() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobStore = MapBackedCryptoSessionStore()
        val alice =
            managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob = managerForPeer(crypto, bobPeer, alicePeer, bobStore)

        bob.decryptMessage(
            alicePeer.device.deviceId,
            alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)),
        )
        bob.encryptMessage(alicePeer.device.deviceId, byteArrayOf(2))

        val sessions = bobStore.loadSessions(alicePeer.device.deviceId)
        assertEquals(1, sessions.size)
        assertEquals(SessionRole.RESPONDER, sessions.single().meta.role)
        assertTrue(sessions.single().canonical)
    }

    @Test
    fun encrypt_skipsSupersededCanonicalSession() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val alice = managerForPeer(
            crypto, alicePeer, bobPeer, aliceStore,
            clock = FakeClock(epochSeconds(100_000L)),
        )

        alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        aliceStore.markSuperseded(
            bobPeer.device.deviceId,
            role = SessionRole.INITIATOR,
            sessionGeneration = 1,
            updatedAt = epochSeconds(99_950L),
        )
        assertNull(aliceStore.loadActiveCanonical(bobPeer.device.deviceId))

        val second = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2))
        val secondDecoded = codec.decodeSessionWireFrame(second)
        assertNotNull(secondDecoded.outerHandshake)
        assertEquals(2, secondDecoded.sessionGeneration)

        val sessions = aliceStore.loadSessions(bobPeer.device.deviceId)
        assertEquals(2, sessions.size)
        assertEquals(
            SessionStatus.SUPERSEDED,
            sessions.single { it.meta.sessionGeneration == 1 }.meta.status,
        )

        val active = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)
        assertNotNull(active)
        assertEquals(SessionStatus.ACTIVE, active.meta.status)
        assertEquals(SessionRole.INITIATOR, active.meta.role)
    }

    @Test
    fun peerMaintenance_idleCanonicalSupersededAfterEncrypt() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 60.seconds,
            supersededSessionRetention = 60.seconds,
        )
        val alice = managerForPeer(
            crypto = crypto,
            local = alicePeer,
            peer = bobPeer,
            sessionStore = aliceStore,
            sessionConfig = config,
        )

        alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        val stale = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        aliceStore.save(
            stale.copy(
                meta = stale.meta.copy(updatedAt = epochSeconds(0L)),
            ),
        )
        cryptoHousekeepingFor(
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = FakeClock(epochSeconds(100_000L)),
        ).run()

        assertNull(aliceStore.loadActiveCanonical(bobPeer.device.deviceId))
        assertEquals(
            SessionStatus.SUPERSEDED,
            aliceStore.loadSessions(bobPeer.device.deviceId).single().meta.status,
        )
    }

    @Test
    fun peerMaintenance_prunesStaleSupersededRow() = runTest {
        val testTime = FakeClock(epochSeconds(100_000L))
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 24.hours,
            supersededSessionRetention = 60.seconds,
        )
        val alice = managerForPeer(
            crypto = crypto,
            local = alicePeer,
            peer = bobPeer,
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = testTime,
        )

        alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        val initiator = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        aliceStore.save(
            initiator.copy(
                meta = initiator.meta.copy(
                    role = SessionRole.RESPONDER,
                    status = SessionStatus.SUPERSEDED,
                    updatedAt = epochSeconds(0L),
                ),
                canonical = false,
            ),
        )
        assertEquals(2, aliceStore.loadSessions(bobPeer.device.deviceId).size)

        cryptoHousekeepingFor(
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = FakeClock(epochSeconds(100_000L)),
        ).run()

        assertEquals(1, aliceStore.loadSessions(bobPeer.device.deviceId).size)
        assertEquals(
            SessionRole.INITIATOR,
            aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!.meta.role
        )
    }

    @Test
    fun supersededSession_stillDecryptsLateGen1Message() = runTest {
        val testTime = FakeClock(epochSeconds(100_000L))
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val bobStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 60.seconds,
            supersededSessionRetention = 60.seconds,
        )
        val alice = managerForPeer(
            crypto = crypto,
            local = alicePeer,
            peer = bobPeer,
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = testTime,
        )
        val bob = managerForPeer(
            crypto = crypto,
            local = bobPeer,
            peer = alicePeer,
            sessionStore = bobStore,
            sessionConfig = config,
            clock = testTime,
        )

        val first = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        bob.decryptMessage(alicePeer.device.deviceId, first)

        val lateFromBob = bob.encryptMessage(alicePeer.device.deviceId, byteArrayOf(7))
        assertEquals(1, codec.decodeSessionWireFrame(lateFromBob).sessionGeneration)

        val stale = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        aliceStore.save(stale.copy(meta = stale.meta.copy(updatedAt = epochSeconds(0L))))
        maintainPeerSessions(
            sessionStore = aliceStore,
            sessionConfig = config,
            peerDeviceId = bobPeer.device.deviceId,
            now = epochSeconds(100_000L),
        )
        assertNull(aliceStore.loadActiveCanonical(bobPeer.device.deviceId))

        val reset = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2))
        assertEquals(2, codec.decodeSessionWireFrame(reset).sessionGeneration)
        bob.decryptMessage(alicePeer.device.deviceId, reset)

        val opened = alice.decryptMessage(bobPeer.device.deviceId, lateFromBob)
        assertContentEquals(byteArrayOf(7), opened)
        assertEquals(
            SessionStatus.SUPERSEDED,
            aliceStore.loadSessions(bobPeer.device.deviceId)
                .single { it.meta.sessionGeneration == 1 }
                .meta.status,
        )
    }

    @Test
    fun idleSupersede_newGenerationHandshakeRoundTrip() = runTest {
        val testTime = FakeClock(epochSeconds(100_000L))
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val bobStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 60.seconds,
            supersededSessionRetention = 60.seconds,
        )
        val alice = managerForPeer(
            crypto = crypto,
            local = alicePeer,
            peer = bobPeer,
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = testTime,
        )
        val bob = managerForPeer(
            crypto = crypto,
            local = bobPeer,
            peer = alicePeer,
            sessionStore = bobStore,
            sessionConfig = config,
            clock = testTime,
        )

        val first = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        bob.decryptMessage(alicePeer.device.deviceId, first)

        val stale = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        aliceStore.save(stale.copy(meta = stale.meta.copy(updatedAt = epochSeconds(0L))))
        maintainPeerSessions(
            sessionStore = aliceStore,
            sessionConfig = config,
            peerDeviceId = bobPeer.device.deviceId,
            now = epochSeconds(100_000L),
        )
        assertNull(aliceStore.loadActiveCanonical(bobPeer.device.deviceId))

        val reset = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2))
        val resetDecoded = codec.decodeSessionWireFrame(reset)
        assertEquals(2, resetDecoded.sessionGeneration)
        assertNotNull(resetDecoded.outerHandshake)

        bob.decryptMessage(alicePeer.device.deviceId, reset)
        val reply = bob.encryptMessage(alicePeer.device.deviceId, byteArrayOf(3))
        val opened = alice.decryptMessage(bobPeer.device.deviceId, reply)
        assertContentEquals(byteArrayOf(3), opened)

        val aliceSessions = aliceStore.loadSessions(bobPeer.device.deviceId)
        assertEquals(2, aliceSessions.size)
        assertEquals(
            SessionStatus.SUPERSEDED,
            aliceSessions.single { it.meta.sessionGeneration == 1 }.meta.status,
        )
        assertEquals(
            2,
            aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!.meta.sessionGeneration
        )
    }

    @Test
    fun inboundGenerationReset_deferredUntilDecryptSucceeds() = runTest {
        val testTime = FakeClock(epochSeconds(100_000L))
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val bobStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 60.seconds,
            supersededSessionRetention = 60.seconds,
        )
        val alice = managerForPeer(
            crypto = crypto,
            local = alicePeer,
            peer = bobPeer,
            sessionStore = aliceStore,
            sessionConfig = config,
            clock = testTime,
        )
        val bob = managerForPeer(
            crypto = crypto,
            local = bobPeer,
            peer = alicePeer,
            sessionStore = bobStore,
            sessionConfig = config,
            clock = testTime,
        )

        val first = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        bob.decryptMessage(alicePeer.device.deviceId, first)

        val stale = aliceStore.loadActiveCanonical(bobPeer.device.deviceId)!!
        aliceStore.save(stale.copy(meta = stale.meta.copy(updatedAt = epochSeconds(0L))))
        maintainPeerSessions(
            sessionStore = aliceStore,
            sessionConfig = config,
            peerDeviceId = bobPeer.device.deviceId,
            now = epochSeconds(100_000L),
        )

        val reset = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2))
        val resetDecoded = codec.decodeSessionWireFrame(reset)
        assertEquals(2, resetDecoded.sessionGeneration)
        val tamperedBody = resetDecoded.ratchet.body.copyOf().also {
            it[it.lastIndex] = (it.last().toInt() xor 0xff).toByte()
        }
        val tampered = codec.encode(resetDecoded.copy(ratchet = resetDecoded.ratchet.copy(body = tamperedBody)))

        assertFailsWith<Exception> {
            bob.decryptMessage(alicePeer.device.deviceId, tampered)
        }

        val bobCanonical = bobStore.loadActiveCanonical(alicePeer.device.deviceId)
        assertNotNull(bobCanonical)
        assertEquals(1, bobCanonical.meta.sessionGeneration)
        assertEquals(SessionStatus.ACTIVE, bobCanonical.meta.status)

        val opened = bob.decryptMessage(alicePeer.device.deviceId, reset)
        assertContentEquals(byteArrayOf(2), opened)
        assertEquals(
            SessionStatus.SUPERSEDED,
            bobStore.loadSessions(alicePeer.device.deviceId)
                .single { it.meta.sessionGeneration == 1 }
                .meta.status,
        )
        assertEquals(
            2,
            bobStore.loadActiveCanonical(alicePeer.device.deviceId)!!.meta.sessionGeneration
        )
    }

    @Test
    fun peerMaintenance_pruneRespectsRetention_perGeneration() = runTest {
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val config = CryptoSessionConfig(
            canonicalIdleSupersede = 24.hours,
            supersededSessionRetention = 60.seconds,
        )

        val gen1 = CryptoSessionRecord(
            peerDeviceId = bobPeer.device.deviceId,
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
        val gen2 = gen1.copy(
            meta = gen1.meta.copy(
                status = SessionStatus.SUPERSEDED,
                sessionGeneration = 2,
                updatedAt = epochSeconds(99_950L),
            ),
        )
        val active = gen1.copy(
            meta = gen1.meta.copy(
                status = SessionStatus.ACTIVE,
                sessionGeneration = 3,
                updatedAt = epochSeconds(100_000L),
            ),
            canonical = true,
        )
        aliceStore.save(gen1)
        aliceStore.save(gen2)
        aliceStore.save(active)

        maintainPeerSessions(
            sessionStore = aliceStore,
            sessionConfig = config,
            peerDeviceId = bobPeer.device.deviceId,
            now = epochSeconds(100_000L),
        )

        val remaining = aliceStore.loadSessions(bobPeer.device.deviceId)
        assertEquals(2, remaining.size)
        assertNull(remaining.singleOrNull { it.meta.sessionGeneration == 1 })
        assertNotNull(remaining.singleOrNull { it.meta.sessionGeneration == 2 })
        assertNotNull(remaining.singleOrNull { it.meta.sessionGeneration == 3 })
    }

    private class Side(
        val identity: TestPeerIdentity,
        val oneTimePreKeys: InMemoryOneTimePreKeyStore,
        val peerOneTimePreKeys: InMemoryPeerOneTimePreKeyStore,
        val store: MapBackedCryptoSessionStore,
        val manager: DefaultCryptoSessionManager,
    ) {
        val id: PeerId get() = identity.device.deviceId
    }

    private suspend fun sideFor(
        local: TestPeerIdentity,
        peer: TestPeerIdentity,
        exposeOneTimePreKeys: (InMemoryOneTimePreKeyStore) -> OneTimePreKeyStore = { it },
    ): Side {
        val opks = InMemoryOneTimePreKeyStore(crypto)
        val peerOpks = InMemoryPeerOneTimePreKeyStore()
        val store = MapBackedCryptoSessionStore(opks)
        return Side(
            identity = local,
            oneTimePreKeys = opks,
            peerOneTimePreKeys = peerOpks,
            store = store,
            manager = managerForPeer(
                crypto = crypto,
                local = local,
                peer = peer,
                sessionStore = store,
                oneTimePreKeys = exposeOneTimePreKeys(opks),
                peerOneTimePreKeys = peerOpks,
            ),
        )
    }

    private suspend fun aliceAndBob(forgedBobOffers: Boolean = false): Pair<Side, Side> {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bob = if (forgedBobOffers) {
            sideFor(bobPeer, alicePeer) { ForgedOfferOneTimePreKeyStore(it, crypto) }
        } else {
            sideFor(bobPeer, alicePeer)
        }
        return sideFor(alicePeer, bobPeer) to bob
    }

    private fun frameOf(bytes: ByteArray): SessionWireFrame = codec.decodeSessionWireFrame(bytes)

    private suspend fun firstRoundTrip(alice: Side, bob: Side) {
        bob.manager.decryptMessage(alice.id, alice.manager.encryptMessage(bob.id, byteArrayOf(1)))
        alice.manager.decryptMessage(bob.id, bob.manager.encryptMessage(alice.id, byteArrayOf(2)))
    }

    @Test
    fun firstContact_isThreeDh_andTheReplyCarriesAnOfferTheInitiatorStores() = runTest {
        val (alice, bob) = aliceAndBob()

        val firstBytes = alice.manager.encryptMessage(bob.id, byteArrayOf(1))
        val first = frameOf(firstBytes)
        assertEquals(X3dhMode.THREE_DH, first.outerHandshake?.mode)
        assertNull(first.outerHandshake?.oneTimePreKeyId)
        bob.manager.decryptMessage(alice.id, firstBytes)
        assertEquals(alice.oneTimePreKeys.reservedIdFor(bob.id), bob.peerOneTimePreKeys.peek(alice.id)?.id)
        assertNull(alice.peerOneTimePreKeys.peek(bob.id))

        alice.manager.decryptMessage(bob.id, bob.manager.encryptMessage(alice.id, byteArrayOf(2)))

        val offered = assertNotNull(alice.peerOneTimePreKeys.peek(bob.id))
        assertEquals(bob.oneTimePreKeys.reservedIdFor(alice.id), offered.id)
        assertEquals(crypto.oneTimePreKeyIdFromPublicKey(offered.publicKey), offered.id)
    }

    @Test
    fun encrypt_repeatedMessagesToAPeer_offerTheSameReservedKey() = runTest {
        val (alice, bob) = aliceAndBob()
        firstRoundTrip(alice, bob)
        val firstOffer = bob.peerOneTimePreKeys.peek(alice.id)

        bob.manager.decryptMessage(alice.id, alice.manager.encryptMessage(bob.id, byteArrayOf(3)))

        assertEquals(firstOffer, bob.peerOneTimePreKeys.peek(alice.id))
        assertEquals(1, alice.oneTimePreKeys.privateKeyIds.size)
    }

    @Test
    fun encrypt_afterSupersede_bootstrapsFourDhOnThePeersOffer_andThePeerConsumesTheKey() = runTest {
        val (alice, bob) = aliceAndBob()
        firstRoundTrip(alice, bob)
        val offeredKey = assertNotNull(alice.peerOneTimePreKeys.peek(bob.id)).id
        alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, 1, epochSeconds(1))

        val bytes = alice.manager.encryptMessage(bob.id, byteArrayOf(3))

        val frame = frameOf(bytes)
        assertEquals(2, frame.sessionGeneration)
        assertEquals(X3dhMode.FOUR_DH, frame.outerHandshake?.mode)
        assertEquals(offeredKey.value, frame.outerHandshake?.oneTimePreKeyId)
        assertNull(alice.peerOneTimePreKeys.peek(bob.id))
        assertContentEquals(byteArrayOf(3), bob.manager.decryptMessage(alice.id, bytes))
        assertNull(bob.oneTimePreKeys.statusOf(offeredKey))
        assertTrue(offeredKey !in bob.oneTimePreKeys.privateKeyIds)

        alice.manager.decryptMessage(bob.id, bob.manager.encryptMessage(alice.id, byteArrayOf(4)))
        val nextOffer = assertNotNull(alice.peerOneTimePreKeys.peek(bob.id))
        assertNotEquals(offeredKey, nextOffer.id)
        assertEquals(nextOffer.id, bob.oneTimePreKeys.reservedIdFor(alice.id))
    }

    @Test
    fun decrypt_duplicateFourDhFirstFlight_isReplayNotUnknownOneTimePreKey() = runTest {
        val (alice, bob) = aliceAndBob()
        firstRoundTrip(alice, bob)
        alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, 1, epochSeconds(1))
        val bytes = alice.manager.encryptMessage(bob.id, byteArrayOf(3))
        assertEquals(X3dhMode.FOUR_DH, frameOf(bytes).outerHandshake?.mode)
        bob.manager.decryptMessage(alice.id, bytes)

        assertFailsWith<CryptoSessionException.Replay> {
            bob.manager.decryptMessage(alice.id, bytes)
        }
    }

    @Test
    fun decrypt_fourDhNamingAKeyReservedForAnotherDevice_throwsUnknownOneTimePreKey() = runTest {
        val (alice, bob) = aliceAndBob()
        val reservedForCarol = bob.oneTimePreKeys.offerFor(PeerId("carol-device"))
        alice.peerOneTimePreKeys.store(bob.id, reservedForCarol)
        val bytes = alice.manager.encryptMessage(bob.id, byteArrayOf(1))
        assertEquals(X3dhMode.FOUR_DH, frameOf(bytes).outerHandshake?.mode)

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> {
            bob.manager.decryptMessage(alice.id, bytes)
        }
        assertEquals(OpkStatus.RESERVED, bob.oneTimePreKeys.statusOf(reservedForCarol.id))
        assertTrue(bob.store.loadSessions(alice.id).isEmpty())
    }

    @Test
    fun decrypt_fourDhNamingAnUnknownKey_throwsUnknownOneTimePreKey() = runTest {
        val (alice, bob) = aliceAndBob()
        val stranger = crypto.generateEncryptionKeyPair()
        alice.peerOneTimePreKeys.store(
            bob.id,
            OpkOffer(crypto.oneTimePreKeyIdFromPublicKey(stranger.publicKey), stranger.publicKey),
        )
        val bytes = alice.manager.encryptMessage(bob.id, byteArrayOf(1))

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> {
            bob.manager.decryptMessage(alice.id, bytes)
        }
        assertTrue(bob.store.loadSessions(alice.id).isEmpty())
    }

    @Test
    fun decrypt_offerDifferentFromTheKeyAnUnrepliedFourDhSessionUsed_supersedesItAndTheNextMessageUsesTheNewKey() = runTest {
        val (alice, bob) = aliceAndBob()
        firstRoundTrip(alice, bob)
        val lostKey = assertNotNull(alice.peerOneTimePreKeys.peek(bob.id)).id
        alice.store.markSuperseded(bob.id, SessionRole.INITIATOR, 1, epochSeconds(1))
        val unreplied = frameOf(alice.manager.encryptMessage(bob.id, byteArrayOf(3)))
        assertEquals(lostKey.value, unreplied.outerHandshake?.oneTimePreKeyId)
        bob.oneTimePreKeys.lose(lostKey)

        alice.manager.decryptMessage(bob.id, bob.manager.encryptMessage(alice.id, byteArrayOf(4)))

        val replacement = assertNotNull(alice.peerOneTimePreKeys.peek(bob.id))
        assertNotEquals(lostKey, replacement.id)
        assertEquals(SessionStatus.SUPERSEDED, alice.store.loadSessions(bob.id).single { it.meta.sessionGeneration == 2 }.meta.status)
        val nextBytes = alice.manager.encryptMessage(bob.id, byteArrayOf(5))
        val next = frameOf(nextBytes)
        assertEquals(3, next.sessionGeneration)
        assertEquals(X3dhMode.FOUR_DH, next.outerHandshake?.mode)
        assertEquals(replacement.id.value, next.outerHandshake?.oneTimePreKeyId)
        assertContentEquals(byteArrayOf(5), bob.manager.decryptMessage(alice.id, nextBytes))
    }

    @Test
    fun decrypt_offerWhoseIdDoesNotDeriveFromItsKey_isIgnored() = runTest {
        val (alice, bob) = aliceAndBob(forgedBobOffers = true)

        firstRoundTrip(alice, bob)

        assertNull(alice.peerOneTimePreKeys.peek(bob.id))
    }

    private fun managerOver(
        identity: TestIdentityResolver,
        sessionStore: CryptoSessionStore,
        clock: FakeClock = FakeClock(epochSeconds(0)),
    ) = DefaultCryptoSessionManager(
        crypto = crypto,
        x3dh = X3dhHandshake(crypto),
        sessionStore = sessionStore,
        localIdentity = identity,
        localKeys = identity,
        peerKeys = identity,
        oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto),
        peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore(),
        clock = clock,
        sessionConfig = MutableStateFlow(CryptoSessionConfig()),
        cryptoLimits = MutableStateFlow(testCryptoLimits()),
        peerLocks = CryptoPeerLocks(),
    )

    @Test
    fun encrypt_unrepliedSessionAfterPeerRotatedSpk_bootstrapsNextGenerationOnTheNewSpk() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobRotated = rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated")
        val aliceStore = MapBackedCryptoSessionStore()
        val aliceIdentity = TestIdentityResolver(alicePeer, mapOf(bobPeer.device.deviceId to bobPeer))
        val alice = managerOver(aliceIdentity, aliceStore)
        val bob = managerOver(
            TestIdentityResolver(
                local = bobRotated,
                peers = mapOf(alicePeer.device.deviceId to alicePeer),
                retiredLocalSignedPreKeys = listOf(bobPeer.signedPreKey),
            ),
            MapBackedCryptoSessionStore(),
        )

        val first = codec.decodeSessionWireFrame(alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)))
        assertEquals(bobPeer.signedPreKey.id.value, first.outerHandshake?.signedPreKeyId)

        aliceIdentity.replacePeer(bobRotated)
        val secondBytes = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2))
        val second = codec.decodeSessionWireFrame(secondBytes)

        assertEquals(2, second.sessionGeneration)
        assertEquals(bobRotated.signedPreKey.id.value, second.outerHandshake?.signedPreKeyId)
        val sessions = aliceStore.loadSessions(bobPeer.device.deviceId)
        assertEquals(SessionStatus.SUPERSEDED, sessions.single { it.meta.sessionGeneration == 1 }.meta.status)
        assertEquals(2, aliceStore.loadActiveCanonical(bobPeer.device.deviceId)?.meta?.sessionGeneration)
        assertContentEquals(byteArrayOf(2), bob.decryptMessage(alicePeer.device.deviceId, secondBytes))
    }

    @Test
    fun encrypt_unrepliedSessionAfterPeerRotatedSpk_peerHoldingBothKeysOpensTheFirstFlightToo() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobRotated = rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated")
        val aliceIdentity = TestIdentityResolver(alicePeer, mapOf(bobPeer.device.deviceId to bobPeer))
        val alice = managerOver(aliceIdentity, MapBackedCryptoSessionStore())
        val bob = managerOver(
            TestIdentityResolver(
                local = bobRotated,
                peers = mapOf(alicePeer.device.deviceId to alicePeer),
                retiredLocalSignedPreKeys = listOf(bobPeer.signedPreKey),
            ),
            MapBackedCryptoSessionStore(),
        )

        val first = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))

        assertContentEquals(byteArrayOf(1), bob.decryptMessage(alicePeer.device.deviceId, first))
    }

    @Test
    fun encrypt_sessionThatAlreadyGotAReply_isNotResetWhenThePeerRotatesSpk() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val aliceIdentity = TestIdentityResolver(alicePeer, mapOf(bobPeer.device.deviceId to bobPeer))
        val alice = managerOver(aliceIdentity, aliceStore)
        val bob = managerForPeer(crypto, bobPeer, alicePeer, MapBackedCryptoSessionStore())
        bob.decryptMessage(
            alicePeer.device.deviceId,
            alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)),
        )
        alice.decryptMessage(
            bobPeer.device.deviceId,
            bob.encryptMessage(alicePeer.device.deviceId, byteArrayOf(2)),
        )

        aliceIdentity.replacePeer(rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated"))
        val followUp = codec.decodeSessionWireFrame(alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(3)))

        assertEquals(1, followUp.sessionGeneration)
        assertNull(followUp.outerHandshake)
        assertEquals(1, aliceStore.loadSessions(bobPeer.device.deviceId).size)
    }

    @Test
    fun encrypt_unrepliedSessionWithUnchangedPeerSpk_keepsItsGeneration() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val aliceStore = MapBackedCryptoSessionStore()
        val alice = managerForPeer(crypto, alicePeer, bobPeer, aliceStore)

        alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))
        val second = codec.decodeSessionWireFrame(alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(2)))

        assertEquals(1, second.sessionGeneration)
        assertEquals(1, aliceStore.loadSessions(bobPeer.device.deviceId).size)
    }

    @Test
    fun decrypt_handshakeNamesASpkTheResponderNoLongerHolds_throwsUnknownSignedPreKey() = runTest {
        val alicePeer = buildTestPeerIdentity(crypto, "alice")
        val bobPeer = buildTestPeerIdentity(crypto, "bob")
        val bobRotated = rotateTestPeerSignedPreKey(crypto, bobPeer, "bob-rotated")
        val bobStore = MapBackedCryptoSessionStore()
        val alice = managerForPeer(crypto, alicePeer, bobPeer, MapBackedCryptoSessionStore())
        val bob = managerOver(
            TestIdentityResolver(bobRotated, mapOf(alicePeer.device.deviceId to alicePeer)),
            bobStore,
        )

        val frame = alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1))

        assertFailsWith<CryptoSessionException.UnknownSignedPreKey> {
            bob.decryptMessage(alicePeer.device.deviceId, frame)
        }
        assertEquals(emptyList(), bobStore.loadSessions(alicePeer.device.deviceId))
    }

    private suspend fun establishInitiator(
        alice: DefaultCryptoSessionManager,
        bob: DefaultCryptoSessionManager,
        alicePeer: TestPeerIdentity,
        bobPeer: TestPeerIdentity,
    ) {
        bob.decryptMessage(
            alicePeer.device.deviceId,
            alice.encryptMessage(bobPeer.device.deviceId, byteArrayOf(1)),
        )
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

/** Reserves keys like [inner] but offers an id that does not derive from the offered public key. */
private class ForgedOfferOneTimePreKeyStore(
    private val inner: InMemoryOneTimePreKeyStore,
    private val crypto: CryptoProvider,
) : OneTimePreKeyStore by inner {
    override suspend fun offerFor(peerDeviceId: PeerId): OpkOffer {
        val real = inner.offerFor(peerDeviceId)
        val other = crypto.generateEncryptionKeyPair().publicKey
        return OpkOffer(real.id, other)
    }
}
