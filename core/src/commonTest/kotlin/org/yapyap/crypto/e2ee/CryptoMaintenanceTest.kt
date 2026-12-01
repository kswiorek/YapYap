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
import org.yapyap.testfixtures.InMemoryOpkRepository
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
        store.save(sessionRecord(bannedPeer, sessionEpoch = 1, role = SessionRole.INITIATOR, canonical = true))
        store.save(sessionRecord(bannedPeer, sessionEpoch = 1, role = SessionRole.RESPONDER, canonical = false))
        store.save(sessionRecord(bannedPeer, sessionEpoch = 2, role = SessionRole.RESPONDER, canonical = true))
        assertEquals(3, store.listByPeer(bannedPeer).size)

        cryptoHousekeepingFor(
            sessionStore = store,
            opkRepository = InMemoryOpkRepository(crypto),
            clock = FakeClock(epochSeconds(0)),
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
        ).run()

        assertTrue(store.listByPeer(bannedPeer).isEmpty())
    }

    @Test
    fun run_activePeer_keepsItsSessions() = runTest {
        val store = MapBackedCryptoSessionStore()
        store.save(sessionRecord(bannedPeer, sessionEpoch = 1, role = SessionRole.INITIATOR, canonical = true))
        store.save(sessionRecord(activePeer, sessionEpoch = 1, role = SessionRole.INITIATOR, canonical = true))

        cryptoHousekeepingFor(
            sessionStore = store,
            opkRepository = InMemoryOpkRepository(crypto),
            clock = FakeClock(epochSeconds(0)),
            peerDirectory = FakePeerKeyDirectory(mapOf(bannedPeer to IdentityStatus.BANNED)),
        ).run()

        assertTrue(store.listByPeer(bannedPeer).isEmpty())
        val kept = store.listByPeer(activePeer).single()
        assertEquals(SessionStatus.ACTIVE, kept.meta.status)
        assertTrue(kept.canonical)
    }

    private fun sessionRecord(
        peerDeviceId: PeerId,
        sessionEpoch: Int,
        role: SessionRole,
        canonical: Boolean,
    ): CryptoSessionRecord =
        CryptoSessionRecord(
            peerDeviceId = peerDeviceId,
            sessionEpoch = sessionEpoch,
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
                x3dhMode = if (sessionEpoch == 1) X3dhMode.THREE_DH else X3dhMode.FOUR_DH,
                handshakeSpkId = "spk-fixture",
                status = SessionStatus.ACTIVE,
                createdAt = epochSeconds(0),
                updatedAt = epochSeconds(0),
            ),
        )
}
