package org.yapyap.crypto.e2ee

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.Test
import kotlin.test.assertEquals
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
