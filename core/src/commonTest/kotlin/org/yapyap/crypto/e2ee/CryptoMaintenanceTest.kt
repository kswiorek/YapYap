package org.yapyap.crypto.e2ee

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.store.OpkStatus
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CryptoMaintenanceTest {

    private val peers = CryptoPeers()
    private val bannedPeer = PeerId("maintenance-banned-peer")
    private val activePeer = PeerId("maintenance-active-peer")

    @AfterTest
    fun closePeers() = peers.close()

    /** A device that has rows for the banned and the active peer, the first one banned. */
    private suspend fun device(): CryptoDevice {
        val device = peers.device(peers.identity("local"))
        device.addPeerRow(bannedPeer)
        device.addPeerRow(activePeer)
        device.ban(bannedPeer)
        return device
    }

    @Test
    fun run_bannedPeer_deletesAllItsSessions() = runTest {
        val device = device()
        device.store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        device.store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.RESPONDER, canonical = false))
        device.store.save(sessionRecord(bannedPeer, generation = 2, role = SessionRole.RESPONDER, canonical = true))
        assertEquals(3, device.store.loadSessions(bannedPeer).size)

        device.maintain()

        assertTrue(device.store.loadSessions(bannedPeer).isEmpty())
    }

    @Test
    fun run_activePeer_keepsItsSessions() = runTest {
        val device = device()
        device.store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))
        device.store.save(sessionRecord(activePeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))

        device.maintain()

        assertTrue(device.store.loadSessions(bannedPeer).isEmpty())
        val kept = device.store.loadSessions(activePeer).single()
        assertEquals(SessionStatus.ACTIVE, kept.meta.status)
        assertTrue(kept.canonical)
    }

    @Test
    fun run_consumedOneTimePreKey_isFinished() = runTest {
        val device = device()
        val secondPeer = PeerId("maintenance-second-active-peer")
        device.addPeerRow(secondPeer)
        val consumed = device.oneTimePreKeys.offerFor(activePeer)
        val reserved = device.oneTimePreKeys.offerFor(secondPeer)
        device.store.save(
            sessionRecord(activePeer, generation = 1, role = SessionRole.RESPONDER, canonical = true),
            consumed.id,
        )
        assertEquals(OpkStatus.CONSUMED, device.statusOf(consumed.id))

        device.maintain()

        assertNull(device.statusOf(consumed.id))
        assertFalse(device.holdsPrivateKey(consumed.id))
        assertEquals(OpkStatus.RESERVED, device.statusOf(reserved.id))
        assertTrue(device.holdsPrivateKey(reserved.id))
    }

    @Test
    fun run_bannedPeerWithoutSessions_forgetsReservationAndStoredOffer() = runTest {
        val device = device()
        val otherPeer = PeerId("other-peer")
        device.addPeerRow(otherPeer)
        val bannedReservation = device.oneTimePreKeys.offerFor(bannedPeer)
        val activeReservation = device.oneTimePreKeys.offerFor(activePeer)
        device.peerOneTimePreKeys.store(bannedPeer, device.oneTimePreKeys.offerFor(otherPeer))
        device.peerOneTimePreKeys.store(activePeer, activeReservation)

        device.maintain()

        assertNull(device.statusOf(bannedReservation.id))
        assertFalse(device.holdsPrivateKey(bannedReservation.id))
        assertNull(device.reservedFor(bannedPeer))
        assertNull(device.offerFrom(bannedPeer))
        assertEquals(activeReservation.id, device.reservedFor(activePeer))
        assertEquals(activeReservation, device.offerFrom(activePeer))
    }

    @Test
    fun run_peerWhoseLockIsHeld_waitsForItBeforeSweepingTheirSessions() = runTest {
        val device = device()
        device.store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))

        val sweep = device.peerLocks.withPeerLock(bannedPeer) {
            val running = launch { device.maintain() }
            testScheduler.runCurrent()
            assertEquals(1, device.store.loadSessions(bannedPeer).size)
            running
        }
        sweep.join()

        assertTrue(device.store.loadSessions(bannedPeer).isEmpty())
    }

    @Test
    fun run_peerWhoseLockIsHeld_doesNotBlockOtherPeers() = runTest {
        val device = device()
        device.store.save(sessionRecord(bannedPeer, generation = 1, role = SessionRole.INITIATOR, canonical = true))

        device.peerLocks.withPeerLock(activePeer) { device.maintain() }

        assertTrue(device.store.loadSessions(bannedPeer).isEmpty())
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
