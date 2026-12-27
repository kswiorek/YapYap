package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.CryptoSessionException
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.RatchetSkippedKeyId
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFails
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
    fun save_load_list_markSuperseded_roundTrip() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val generation1 = sampleRecord(peer, generation = 1, status = SessionStatus.ACTIVE)
        val generation2 = sampleRecord(peer, generation = 2, status = SessionStatus.ACTIVE)

        store.save(generation1)
        store.save(generation2)

        assertRecordEquals(generation2, store.loadActiveCanonical(peer)!!)
        assertEquals(2, store.loadSessions(peer).size)
        assertRecordEquals(generation1.copy(canonical = false), store.loadSessions(peer)[0])
        assertRecordEquals(generation2, store.loadSessions(peer)[1])

        store.markSuperseded(peer, SessionRole.INITIATOR, sessionGeneration = 2, updatedAt = epochSeconds(3_000L))
        assertNull(store.loadActiveCanonical(peer))
        val superseded = store.loadSessions(peer).single { it.meta.sessionGeneration == 2 }
        assertEquals(SessionStatus.SUPERSEDED, superseded.meta.status)
        assertEquals(epochSeconds(3_000L), superseded.meta.updatedAt)
        assertEquals(SessionStatus.ACTIVE, store.loadSessions(peer).single { it.meta.sessionGeneration == 1 }.meta.status)
    }

    @Test
    fun save_withConsumedOneTimePreKey_marksItConsumedWithTheSession() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val keyStore = InMemoryKeyStore()
        val oneTimePreKeys = DefaultOneTimePreKeyStore(db, keyStore, DefaultCryptoProvider())
        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val offer = oneTimePreKeys.offerFor(peer)

        store.save(sampleRecord(peer, generation = 1, status = SessionStatus.ACTIVE), offer.id)

        assertEquals(1, store.loadSessions(peer).size)
        assertNull(oneTimePreKeys.findReserved(offer.id, peer))
        assertEquals(listOf(offer.id), oneTimePreKeys.ids())
        oneTimePreKeys.finishConsumed()
        assertTrue(oneTimePreKeys.ids().isEmpty())
    }

    @Test
    fun save_withoutConsumedOneTimePreKey_leavesTheReservation() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val oneTimePreKeys = DefaultOneTimePreKeyStore(db, InMemoryKeyStore(), DefaultCryptoProvider())
        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val offer = oneTimePreKeys.offerFor(peer)

        store.save(sampleRecord(peer, generation = 1, status = SessionStatus.ACTIVE))

        assertEquals(offer.id, oneTimePreKeys.findReserved(offer.id, peer)?.id)
    }

    @Test
    fun save_failingSessionWrite_doesNotConsumeTheOneTimePreKey() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val oneTimePreKeys = DefaultOneTimePreKeyStore(db, InMemoryKeyStore(), DefaultCryptoProvider())
        val store = DefaultCryptoSessionStore(db)
        val offer = oneTimePreKeys.offerFor(FixtureRemotePeerId)
        val unknownPeer = PeerId("fixtureunknownpeeriddddddddddddddddddddddddddddddddddddddddd")

        assertFails { store.save(sampleRecord(unknownPeer, generation = 1, status = SessionStatus.ACTIVE), offer.id) }

        assertEquals(offer.id, oneTimePreKeys.findReserved(offer.id, FixtureRemotePeerId)?.id)
    }

    @Test
    fun latestGeneration_perRole_returnsHighestOrNull() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        store.save(sampleRecord(peer, generation = 1, status = SessionStatus.ACTIVE, role = SessionRole.INITIATOR))
        store.save(sampleRecord(peer, generation = 3, status = SessionStatus.ACTIVE, role = SessionRole.INITIATOR))

        assertEquals(3, store.latestGeneration(peer, SessionRole.INITIATOR))
        assertNull(store.latestGeneration(peer, SessionRole.RESPONDER))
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
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false
        )

        store.save(initiator)
        store.save(responder)

        assertEquals(2, store.loadSessions(peer).size)
        assertEquals(SessionRole.INITIATOR, store.loadActiveCanonical(peer)!!.meta.role)

        store.setCanonical(peer, SessionRole.INITIATOR, sessionGeneration = 1, canonical = false)
        store.setCanonical(peer, SessionRole.RESPONDER, sessionGeneration = 1, canonical = true)
        assertEquals(SessionRole.RESPONDER, store.loadActiveCanonical(peer)!!.meta.role)
        assertFalse(
            store.loadSessions(peer).single { it.meta.role == SessionRole.INITIATOR }.canonical
        )
        assertTrue(
            store.loadSessions(peer).single { it.meta.role == SessionRole.RESPONDER }.canonical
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
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false,
        )

        store.save(loneResponder)

        val canonical = store.loadActiveCanonical(peer)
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
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = true
        )

        store.save(initiator)
        store.save(responder)

        val canonicalCount = store.loadSessions(peer).count { it.canonical }
        assertEquals(1, canonicalCount)
        assertEquals(SessionRole.RESPONDER, store.loadActiveCanonical(peer)!!.meta.role)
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
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.INITIATOR,
            canonical = true
        )
        val responder = sampleRecord(
            peer,
            generation = 1,
            status = SessionStatus.ACTIVE,
            role = SessionRole.RESPONDER,
            canonical = false
        )
        store.save(initiator)
        store.save(responder)

        store.markSuperseded(
            peer,
            role = SessionRole.INITIATOR,
            sessionGeneration = 1,
            updatedAt = epochSeconds(2_000L),
        )

        assertEquals(
            SessionStatus.SUPERSEDED,
            store.loadSessions(peer).single { it.meta.role == SessionRole.INITIATOR }.meta.status
        )
        assertEquals(
            SessionStatus.ACTIVE,
            store.loadSessions(peer).single { it.meta.role == SessionRole.RESPONDER }.meta.status
        )
        assertNull(store.loadActiveCanonical(peer))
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
        store.save(sampleRecord(FixtureRemotePeerId, generation = 1, status = SessionStatus.ACTIVE))
        store.save(sampleRecord(FixtureRemotePeerId, generation = 2, status = SessionStatus.ACTIVE))
        store.save(sampleRecord(otherPeer, generation = 1, status = SessionStatus.ACTIVE))

        store.deletePeer(FixtureRemotePeerId)

        assertTrue(store.loadSessions(FixtureRemotePeerId).isEmpty())
        assertNull(store.loadActiveCanonical(FixtureRemotePeerId))
        assertEquals(listOf(otherPeer), store.listPeerDeviceIds())
        assertEquals(1, store.loadSessions(otherPeer).size)
        assertEquals(1, store.loadSessions(otherPeer).single().ratchetState.skippedMessageKeys.size)
    }

    @Test
    fun save_withAnAlreadyConsumedOneTimePreKey_throwsUnknownOneTimePreKeyAndPersistsNothing() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val oneTimePreKeys = DefaultOneTimePreKeyStore(db, InMemoryKeyStore(), DefaultCryptoProvider())
        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val offer = oneTimePreKeys.offerFor(peer)
        store.save(sampleRecord(peer, generation = 1, status = SessionStatus.ACTIVE), offer.id)

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> {
            store.save(sampleRecord(peer, generation = 2, status = SessionStatus.ACTIVE), offer.id)
        }

        assertEquals(listOf(1), store.loadSessions(peer).map { it.meta.sessionGeneration })
    }

    @Test
    fun save_withAnUnknownOneTimePreKey_throwsUnknownOneTimePreKeyAndPersistsNothing() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val crypto = DefaultCryptoProvider()
        val store = DefaultCryptoSessionStore(db)
        val stranger = crypto.oneTimePreKeyIdFromPublicKey(crypto.generateEncryptionKeyPair().publicKey)

        assertFailsWith<CryptoSessionException.UnknownOneTimePreKey> {
            store.save(sampleRecord(FixtureRemotePeerId, generation = 1, status = SessionStatus.ACTIVE), stranger)
        }

        assertTrue(store.loadSessions(FixtureRemotePeerId).isEmpty())
    }

    @Test
    fun nextInitiatorGeneration_firstUse_returnsOne() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)

        assertEquals(1, DefaultCryptoSessionStore(db).nextInitiatorGeneration(FixtureRemotePeerId))
    }

    @Test
    fun nextInitiatorGeneration_afterTheRowsWerePruned_neverReusesANumber() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val store = DefaultCryptoSessionStore(db)
        val peer = FixtureRemotePeerId
        val first = store.nextInitiatorGeneration(peer)
        store.save(sampleRecord(peer, generation = first, status = SessionStatus.ACTIVE, role = SessionRole.INITIATOR))
        val second = store.nextInitiatorGeneration(peer)
        store.save(sampleRecord(peer, generation = second, status = SessionStatus.ACTIVE, role = SessionRole.INITIATOR))

        store.deleteSession(peer, SessionRole.INITIATOR, first)
        store.deleteSession(peer, SessionRole.INITIATOR, second)

        assertEquals(listOf(1, 2), listOf(first, second))
        assertTrue(store.loadSessions(peer).isEmpty())
        assertEquals(3, store.nextInitiatorGeneration(peer))
    }

    @Test
    fun nextInitiatorGeneration_aboveStoredInitiatorRowsNotYetMarked_exceedsThem() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val store = DefaultCryptoSessionStore(db)
        store.save(sampleRecord(FixtureRemotePeerId, generation = 5, status = SessionStatus.ACTIVE, role = SessionRole.INITIATOR))

        assertEquals(6, store.nextInitiatorGeneration(FixtureRemotePeerId))
    }

    @Test
    fun nextInitiatorGeneration_isAboveThePeersSessions() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val store = DefaultCryptoSessionStore(db)
        store.save(sampleRecord(FixtureRemotePeerId, generation = 7, status = SessionStatus.ACTIVE, role = SessionRole.RESPONDER))

        assertEquals(8, store.nextInitiatorGeneration(FixtureRemotePeerId))
    }

    @Test
    fun raiseGenerationMark_raisesTheNextGeneration_andNeverLowersIt() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val store = DefaultCryptoSessionStore(db)

        store.raiseGenerationMark(FixtureRemotePeerId, 5)
        store.raiseGenerationMark(FixtureRemotePeerId, 3)

        assertEquals(6, store.nextInitiatorGeneration(FixtureRemotePeerId))
    }

    @Test
    fun deletePeer_clearsTheInitiatorGenerationMark() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        val store = DefaultCryptoSessionStore(db)
        store.nextInitiatorGeneration(FixtureRemotePeerId)
        store.nextInitiatorGeneration(FixtureRemotePeerId)

        store.deletePeer(FixtureRemotePeerId)

        assertEquals(1, store.nextInitiatorGeneration(FixtureRemotePeerId))
    }

    private fun assertRecordEquals(expected: CryptoSessionRecord, actual: CryptoSessionRecord) {
        assertEquals(expected.peerDeviceId, actual.peerDeviceId)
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
        assertEquals(expectedMeta.status, actualMeta.status)
        assertEquals(expectedMeta.createdAt, actualMeta.createdAt)
        assertEquals(expectedMeta.sessionGeneration, actualMeta.sessionGeneration)
        assertEquals(expectedMeta.updatedAt, actualMeta.updatedAt)
        assertEquals(expected.canonical, actual.canonical)
    }

    private fun sampleRecord(
        peerDeviceId: PeerId,
        generation: Int,
        status: SessionStatus,
        role: SessionRole = SessionRole.INITIATOR,
        canonical: Boolean = true,
    ): CryptoSessionRecord =
        CryptoSessionRecord(
            peerDeviceId = peerDeviceId,
            canonical = canonical,
            ratchetState = RatchetSessionState(
                rootKey = byteArrayOf(0x10, 0x11),
                sendChainKey = byteArrayOf(0x20),
                recvChainKey = null,
                sendMessageNumber = generation,
                recvMessageNumber = generation + 1,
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
                x3dhMode = if (generation == 1) X3dhMode.THREE_DH else X3dhMode.FOUR_DH,
                handshakeSpkId = "spk-fixture",
                handshakeOpkId = if (generation == 2) "opk-fixture" else null,
                initiatorEphemeralPrivateKey = byteArrayOf(0x60),
                initiatorEphemeralPublicKey = byteArrayOf(0x61),
                sessionGeneration = generation,
                status = status,
                createdAt = epochSeconds(1_000L + generation),
                updatedAt = epochSeconds(2_000L + generation),
            ),
        )
}
