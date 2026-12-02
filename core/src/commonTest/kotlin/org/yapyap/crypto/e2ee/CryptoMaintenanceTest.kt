package org.yapyap.crypto.e2ee

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryOneTimePreKeyStore
import org.yapyap.testfixtures.InMemoryPeerOneTimePreKeyStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CryptoMaintenanceTest {

    private val crypto = DefaultCryptoProvider()
    private val bannedPeer = PeerId("maintenance-banned-peer")
    private val activePeer = PeerId("maintenance-active-peer")

    @Test
    fun run_bannedPeer_deletesAllItsSessions() = runTest {
        val store = MapBackedCryptoSessionStore()
        store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.RESPONDER, canonical = false))
        store.save(sessionRecord(bannedPeer, generation = 2, role = SessionRole.RESPONDER, canonical = true))
        assertEquals(3, store.loadSessions(bannedPeer).size)

        cryptoHousekeepingFor(
            sessionStore = store,
            clock = FakeClock(epochSeconds(0)),
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
        ).run()

        assertTrue(store.loadSessions(bannedPeer).isEmpty())
    }

    @Test
    fun run_activePeer_keepsItsSessions() = runTest {
        val store = MapBackedCryptoSessionStore()
        store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        store.save(sessionRecord(activePeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))

        cryptoHousekeepingFor(
            sessionStore = store,
            clock = FakeClock(epochSeconds(0)),
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
        ).run()

        assertTrue(store.loadSessions(bannedPeer).isEmpty())
        val kept = store.loadSessions(activePeer).single()
        assertEquals(SessionStatus.ACTIVE, kept.meta.status)
        assertTrue(kept.canonical)
    }

    @Test
    fun run_consumedOneTimePreKey_isFinished() = runTest {
        val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
        val store = MapBackedCryptoSessionStore(oneTimePreKeys)
        val consumed = oneTimePreKeys.offerFor(activePeer)
        val reserved = oneTimePreKeys.offerFor(bannedPeer)
        store.save(sessionRecord(activePeer, generation = 1, role = SessionRole.RESPONDER, canonical = true), consumed.id)
        assertEquals(OpkStatus.CONSUMED, oneTimePreKeys.statusOf(consumed.id))

        cryptoHousekeepingFor(sessionStore = store, oneTimePreKeys = oneTimePreKeys).run()

        assertNull(oneTimePreKeys.statusOf(consumed.id))
        assertTrue(consumed.id !in oneTimePreKeys.privateKeyIds)
        assertEquals(OpkStatus.RESERVED, oneTimePreKeys.statusOf(reserved.id))
        assertTrue(reserved.id in oneTimePreKeys.privateKeyIds)
    }

    @Test
    fun run_bannedPeerWithoutSessions_forgetsReservationAndStoredOffer() = runTest {
        val oneTimePreKeys = InMemoryOneTimePreKeyStore(crypto)
        val peerOneTimePreKeys = InMemoryPeerOneTimePreKeyStore()
        val bannedReservation = oneTimePreKeys.offerFor(bannedPeer)
        val activeReservation = oneTimePreKeys.offerFor(activePeer)
        peerOneTimePreKeys.store(bannedPeer, oneTimePreKeys.offerFor(PeerId("other-peer")))
        peerOneTimePreKeys.store(activePeer, activeReservation)

        cryptoHousekeepingFor(
            sessionStore = MapBackedCryptoSessionStore(),
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
            oneTimePreKeys = oneTimePreKeys,
            peerOneTimePreKeys = peerOneTimePreKeys,
        ).run()

        assertNull(oneTimePreKeys.statusOf(bannedReservation.id))
        assertTrue(bannedReservation.id !in oneTimePreKeys.privateKeyIds)
        assertNull(oneTimePreKeys.reservedIdFor(bannedPeer))
        assertNull(peerOneTimePreKeys.peek(bannedPeer))
        assertEquals(activeReservation.id, oneTimePreKeys.reservedIdFor(activePeer))
        assertEquals(activeReservation, peerOneTimePreKeys.peek(activePeer))
    }

    @Test
    fun run_peerWhoseLockIsHeld_waitsForItBeforeSweepingTheirSessions() = runTest {
        val store = MapBackedCryptoSessionStore()
        store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        val peerLocks = CryptoPeerLocks()
        val maintenance = cryptoHousekeepingFor(
            sessionStore = store,
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
            peerLocks = peerLocks,
        )

        val sweep = peerLocks.withPeerLock(bannedPeer) {
            val running = launch { maintenance.run() }
            testScheduler.runCurrent()
            assertEquals(1, store.loadSessions(bannedPeer).size)
            running
        }
        sweep.join()

        assertTrue(store.loadSessions(bannedPeer).isEmpty())
    }

    @Test
    fun run_peerWhoseLockIsHeld_doesNotBlockOtherPeers() = runTest {
        val store = MapBackedCryptoSessionStore()
        store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        val peerLocks = CryptoPeerLocks()
        val maintenance = cryptoHousekeepingFor(
            sessionStore = store,
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
            peerLocks = peerLocks,
        )

        peerLocks.withPeerLock(activePeer) { maintenance.run() }

        assertTrue(store.loadSessions(bannedPeer).isEmpty())
    }

    private fun sessionRecord(
        peerDeviceId: PeerId,
        generation: Int,
        role: SessionRole,
        canonical: Boolean,
    ): CryptoSessionRecord =
        CryptoSessionRecord(
            peerDeviceId = peerDeviceId,
            canonical = canonical,
            ratchetState = RatchetSessionState(
                rootKey = byteArrayOf(0x10, 0x11),
                sendChainKey = byteArrayOf(0x20),
                recvChainKey = null,
                sendMessageNumber = 1,
                recvMessageNumber = 1,
                previousSendChainLength = 0,
                localDhPrivateKey = byteArrayOf(0x30),
                localDhPublicKey = byteArrayOf(0x31),
                remoteDhPublicKey = byteArrayOf(0x32),
                skippedMessageKeys = emptyMap(),
            ),
            meta = CryptoSessionMeta(
                role = role,
                x3dhMode = X3dhMode.THREE_DH,
                sessionGeneration = generation,
                handshakeSpkId = "spk-fixture",
                status = SessionStatus.ACTIVE,
                createdAt = epochSeconds(0),
                updatedAt = epochSeconds(0),
            ),
        )
}
