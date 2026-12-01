package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.RatchetSkippedKeyId
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultCryptoSessionStoreJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    @Test
    fun save_load_list_latestEpoch_markSuperseded_roundTrip() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val epoch1 = sampleRecord(peer, sessionEpoch = 1, status = SessionStatus.ACTIVE)
        val epoch2 = sampleRecord(peer, sessionEpoch = 2, status = SessionStatus.ACTIVE)

        store.save(epoch1)
        store.save(epoch2)

        assertNull(store.loadActiveCanonical(peer, sessionEpoch = 3))
        assertRecordEquals(epoch1, store.loadActiveCanonical(peer, sessionEpoch = 1)!!)
        assertRecordEquals(epoch2, store.loadActiveCanonical(peer, sessionEpoch = 2)!!)
        assertEquals(2, store.latestEncryptEpoch(peer))
        assertEquals(2, store.listByPeer(peer).size)
        assertRecordEquals(epoch1, store.listByPeer(peer)[0])
        assertRecordEquals(epoch2, store.listByPeer(peer)[1])

        store.markEpochSuperseded(peer, sessionEpoch = 1, updatedAt = epochSeconds(3_000L))
        assertNull(store.loadActiveCanonical(peer, sessionEpoch = 1))
        val superseded = store.loadSessions(peer, sessionEpoch = 1).single()
        assertEquals(SessionStatus.SUPERSEDED, superseded.meta.status)
        assertEquals(epochSeconds(3_000L), superseded.meta.updatedAt)
        assertEquals(SessionStatus.ACTIVE, store.loadActiveCanonical(peer, sessionEpoch = 2)!!.meta.status)
    }

    @Test
    fun latestEncryptEpoch_ignoresPendingEpoch2() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        store.save(sampleRecord(peer, sessionEpoch = 1, status = SessionStatus.ACTIVE))
        store.save(sampleRecord(peer, sessionEpoch = 2, status = SessionStatus.PENDING))

        assertEquals(1, store.latestEncryptEpoch(peer))
        assertNull(store.loadActiveCanonical(peer, sessionEpoch = 2))
    }

    @Test
    fun save_dualRoleSessions_loadActiveCanonical_setCanonical() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val initiator = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false
        )

        store.save(initiator)
        store.save(responder)

        assertEquals(2, store.loadSessions(peer, sessionEpoch = 1).size)
        assertEquals(SessionRole.INITIATOR, store.loadActiveCanonical(peer, sessionEpoch = 1)!!.meta.role)

        store.setCanonical(peer, sessionEpoch = 1, SessionRole.INITIATOR, sessionGeneration = 1, canonical = false)
        store.setCanonical(peer, sessionEpoch = 1, SessionRole.RESPONDER, sessionGeneration = 1, canonical = true)
        assertEquals(SessionRole.RESPONDER, store.loadActiveCanonical(peer, sessionEpoch = 1)!!.meta.role)
        assertFalse(
            store.loadSessions(peer, sessionEpoch = 1).single { it.meta.role == SessionRole.INITIATOR }.canonical
        )
        assertTrue(
            store.loadSessions(peer, sessionEpoch = 1).single { it.meta.role == SessionRole.RESPONDER }.canonical
        )
    }

    @Test
    fun save_loneNonCanonicalSession_promotedToCanonical() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val loneResponder = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false,
        )

        store.save(loneResponder)

        val canonical = store.loadActiveCanonical(peer, sessionEpoch = 1)
        assertNotNull(canonical)
        assertTrue(canonical.canonical)
        assertEquals(SessionRole.RESPONDER, canonical.meta.role)
    }

    @Test
    fun save_dualCanonicalActiveSessions_keepsSingleCanonical() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val initiator = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = true
        )

        store.save(initiator)
        store.save(responder)

        val canonicalCount = store.loadSessions(peer, sessionEpoch = 1).count { it.canonical }
        assertEquals(1, canonicalCount)
        assertEquals(SessionRole.RESPONDER, store.loadActiveCanonical(peer, sessionEpoch = 1)!!.meta.role)
    }

    @Test
    fun markSuperseded_byRole_leavesOtherRoleActive() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val initiator = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            sessionEpoch = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false
        )
        store.save(initiator)
        store.save(responder)

        store.markSuperseded(
            peer,
            sessionEpoch = 1,
            role = SessionRole.INITIATOR,
            sessionGeneration = 1,
            updatedAt = epochSeconds(2_000L),
        )

        assertEquals(
            SessionStatus.SUPERSEDED,
            store.loadSessions(peer, sessionEpoch = 1).single { it.meta.role == SessionRole.INITIATOR }.meta.status
        )
        assertEquals(
            SessionStatus.ACTIVE,
            store.loadSessions(peer, sessionEpoch = 1).single { it.meta.role == SessionRole.RESPONDER }.meta.status
        )
        assertNull(store.loadActiveCanonical(peer, sessionEpoch = 1))
    }

    @Test
    fun deletePeer_removesSessionsAndSkippedKeys_keepsOtherPeers() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val otherPeer = PeerId("fixtureotherpeeridcccccccccccccccccccccccccccccccccccccccccccccccc")
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        seedPeerDevice(db, FixtureAccountId, otherPeer)

        val store = DefaultCryptoSessionStore(db)
        store.save(sampleRecord(FixtureRemotePeerId, sessionEpoch = 1, status = SessionStatus.ACTIVE))
        store.save(sampleRecord(FixtureRemotePeerId, sessionEpoch = 2, status = SessionStatus.ACTIVE))
        store.save(sampleRecord(otherPeer, sessionEpoch = 1, status = SessionStatus.ACTIVE))

        store.deletePeer(FixtureRemotePeerId)

        assertTrue(store.listByPeer(FixtureRemotePeerId).isEmpty())
        assertNull(store.loadActiveCanonical(FixtureRemotePeerId, sessionEpoch = 1))
        assertEquals(listOf(otherPeer), store.listPeerDeviceIds())
        assertEquals(1, store.listByPeer(otherPeer).size)
        assertEquals(1, store.listByPeer(otherPeer).single().ratchetState.skippedMessageKeys.size)
    }

    private fun assertRecordEquals(expected: CryptoSessionRecord, actual: CryptoSessionRecord) {
        assertEquals(expected.peerDeviceId, actual.peerDeviceId)
        assertEquals(expected.sessionEpoch, actual.sessionEpoch)
        val expectedRatchet = expected.ratchetState
        val actualRatchet = actual.ratchetState
        assertContentEquals(expectedRatchet.rootKey, actualRatchet.rootKey)
        assertContentEquals(expectedRatchet.sendChainKey, actualRatchet.sendChainKey)
        assertContentEquals(expectedRatchet.recvChainKey, actualRatchet.recvChainKey)
        assertEquals(expectedRatchet.sendMessageNumber, actualRatchet.sendMessageNumber)
        assertEquals(expectedRatchet.recvMessageNumber, actualRatchet.recvMessageNumber)
        assertEquals(expectedRatchet.previousSendChainLength, actualRatchet.previousSendChainLength)
        assertContentEquals(expectedRatchet.localDhPrivateKey, actualRatchet.localDhPrivateKey)
        assertContentEquals(expectedRatchet.localDhPublicKey, actualRatchet.localDhPublicKey)
        assertContentEquals(expectedRatchet.remoteDhPublicKey, actualRatchet.remoteDhPublicKey)
        assertEquals(expectedRatchet.skippedMessageKeys.size, actualRatchet.skippedMessageKeys.size)
        for ((key, value) in expectedRatchet.skippedMessageKeys) {
            val loaded = actualRatchet.skippedMessageKeys.entries.first { (k, _) -> k == key }.value
            assertContentEquals(value, loaded)
        }
        val expectedMeta = expected.meta
        val actualMeta = actual.meta
        assertEquals(expectedMeta.role, actualMeta.role)
        assertEquals(expectedMeta.x3dhMode, actualMeta.x3dhMode)
        assertEquals(expectedMeta.handshakeSpkId, actualMeta.handshakeSpkId)
        assertEquals(expectedMeta.handshakeOpkId, actualMeta.handshakeOpkId)
        assertContentEquals(expectedMeta.initiatorEphemeralPrivateKey, actualMeta.initiatorEphemeralPrivateKey)
        assertContentEquals(expectedMeta.initiatorEphemeralPublicKey, actualMeta.initiatorEphemeralPublicKey)
        assertEquals(expectedMeta.offeredOpkId, actualMeta.offeredOpkId)
        assertEquals(expectedMeta.status, actualMeta.status)
        assertEquals(expectedMeta.createdAt, actualMeta.createdAt)
        assertEquals(expectedMeta.sessionGeneration, actualMeta.sessionGeneration)
        assertEquals(expectedMeta.updatedAt, actualMeta.updatedAt)
        assertEquals(expected.canonical, actual.canonical)
    }

    private fun sampleRecord(
        peerDeviceId: PeerId,
        sessionEpoch: Int,
        status: SessionStatus,
        role: SessionRole = if (sessionEpoch == 1) SessionRole.INITIATOR else SessionRole.RESPONDER,
        canonical: Boolean = true,
    ): CryptoSessionRecord =
        CryptoSessionRecord(
            peerDeviceId = peerDeviceId,
            sessionEpoch = sessionEpoch,
            canonical = canonical,
            ratchetState = RatchetSessionState(
                rootKey = byteArrayOf(0x10, 0x11),
                sendChainKey = byteArrayOf(0x20),
                recvChainKey = null,
                sendMessageNumber = sessionEpoch,
                recvMessageNumber = sessionEpoch + 1,
                previousSendChainLength = 0,
                localDhPrivateKey = byteArrayOf(0x30),
                localDhPublicKey = byteArrayOf(0x31),
                remoteDhPublicKey = byteArrayOf(0x32),
                skippedMessageKeys = mapOf(
                    RatchetSkippedKeyId(byteArrayOf(0x40), messageNumber = 1) to byteArrayOf(0x50),
                ),
            ),
            meta = CryptoSessionMeta(
                role = role,
                x3dhMode = if (sessionEpoch == 1) X3dhMode.THREE_DH else X3dhMode.FOUR_DH,
                handshakeSpkId = "spk-fixture",
                handshakeOpkId = if (sessionEpoch == 2) "opk-fixture" else null,
                initiatorEphemeralPrivateKey = byteArrayOf(0x60),
                initiatorEphemeralPublicKey = byteArrayOf(0x61),
                offeredOpkId = if (sessionEpoch == 1) "opk-offered" else null,
                status = status,
                createdAt = epochSeconds(1_000L + sessionEpoch),
                updatedAt = epochSeconds(2_000L + sessionEpoch),
            ),
        )
}
