package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.CryptoException
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.YapYapDatabase
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultOneTimePreKeyStoreJvmTest {

    private val crypto = DefaultCryptoProvider()
    private val otherPeer = PeerId("fixtureotherpeeridcccccccccccccccccccccccccccccccccccccccccc")

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private class Fixture(
        val store: DefaultOneTimePreKeyStore,
        val keyStore: InMemoryKeyStore,
        val database: YapYapDatabase,
    )

    private suspend fun fixture(): Fixture {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        seedPeerDevice(db, FixtureAccountId, otherPeer)
        val keyStore = InMemoryKeyStore()
        return Fixture(
            store = DefaultOneTimePreKeyStore(db, keyStore, crypto, FakeClock(epochSeconds(1_000L))),
            keyStore = keyStore,
            database = db,
        )
    }

    @Test
    fun offerFor_samePeer_returnsTheSameReservedKey() = runTest {
        val f = fixture()

        val first = f.store.offerFor(FixtureRemotePeerId)
        val second = f.store.offerFor(FixtureRemotePeerId)

        assertEquals(first.id, second.id)
        assertEquals(first.publicKey, second.publicKey)
        assertEquals(crypto.oneTimePreKeyIdFromPublicKey(first.publicKey), first.id)
        assertEquals(listOf(first.id), f.store.ids())
    }

    @Test
    fun offerFor_differentPeers_reserveDistinctKeys() = runTest {
        val f = fixture()

        val forRemote = f.store.offerFor(FixtureRemotePeerId)
        val forOther = f.store.offerFor(otherPeer)

        assertNotEquals(forRemote.id, forOther.id)
        assertEquals(setOf(forRemote.id, forOther.id), f.store.ids().toSet())
        assertEquals(setOf(FixtureRemotePeerId, otherPeer), f.store.reservedPeers().toSet())
    }

    @Test
    fun offerFor_putsThePrivateHalfInTheKeyring() = runTest {
        val f = fixture()

        val offer = f.store.offerFor(FixtureRemotePeerId)

        assertNotNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(offer.id)))
    }

    @Test
    fun findReserved_reservedForThePeer_returnsTheKeyWithItsPrivateHalf() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)

        val found = assertNotNull(f.store.findReserved(offer.id, FixtureRemotePeerId))

        assertEquals(offer.id, found.id)
        assertEquals(offer.publicKey, found.publicKey)
        assertContentEquals(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(offer.id)), found.privateKey.bytes)
    }

    @Test
    fun findReserved_reservedForAnotherPeer_returnsNull() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)

        assertNull(f.store.findReserved(offer.id, otherPeer))
        assertEquals(listOf(offer.id), f.store.ids())
    }

    @Test
    fun findReserved_unknownId_returnsNull() = runTest {
        val f = fixture()
        val stranger = crypto.generateEncryptionKeyPair()

        assertNull(f.store.findReserved(crypto.oneTimePreKeyIdFromPublicKey(stranger.publicKey), FixtureRemotePeerId))
    }

    @Test
    fun findReserved_consumedKey_returnsNull() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)
        f.database.cryptoQueries.markOneTimePreKeyConsumed(offer.id)

        assertNull(f.store.findReserved(offer.id, FixtureRemotePeerId))
    }

    @Test
    fun findReserved_missingKeyringHalf_dropsTheRowSoTheNextOfferIsFresh() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)
        f.keyStore.deleteKey(KeySlot.OneTimePreKeyPrivate(offer.id))

        assertNull(f.store.findReserved(offer.id, FixtureRemotePeerId))

        assertTrue(f.store.ids().isEmpty())
        val fresh = f.store.offerFor(FixtureRemotePeerId)
        assertNotEquals(offer.id, fresh.id)
    }

    @Test
    fun finishConsumed_deletesKeyringHalfAndRowOfConsumedKeysOnly() = runTest {
        val f = fixture()
        val consumed = f.store.offerFor(FixtureRemotePeerId)
        val reserved = f.store.offerFor(otherPeer)
        f.database.cryptoQueries.markOneTimePreKeyConsumed(consumed.id)

        f.store.finishConsumed()

        assertEquals(listOf(reserved.id), f.store.ids())
        assertNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(consumed.id)))
        assertNotNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(reserved.id)))
        assertEquals(listOf(otherPeer), f.store.reservedPeers())
    }

    @Test
    fun offerFor_afterTheReservationWasConsumed_reservesAFreshKey() = runTest {
        val f = fixture()
        val first = f.store.offerFor(FixtureRemotePeerId)
        f.database.cryptoQueries.markOneTimePreKeyConsumed(first.id)

        val second = f.store.offerFor(FixtureRemotePeerId)

        assertNotEquals(first.id, second.id)
        assertEquals(second.id, f.store.findReserved(second.id, FixtureRemotePeerId)?.id)
    }

    @Test
    fun forgetPeer_deletesItsKeysAndLeavesOthers() = runTest {
        val f = fixture()
        val forgotten = f.store.offerFor(FixtureRemotePeerId)
        val kept = f.store.offerFor(otherPeer)

        f.store.forgetPeer(FixtureRemotePeerId)

        assertEquals(listOf(kept.id), f.store.ids())
        assertNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(forgotten.id)))
        assertNotNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(kept.id)))
    }

    @Test
    fun ids_includesConsumedKeysNotYetFinished() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)
        f.database.cryptoQueries.markOneTimePreKeyConsumed(offer.id)

        assertEquals(listOf(offer.id), f.store.ids())
    }

    @Test
    fun findReserved_keyringUnavailable_throwsKeyringUnavailableAndKeepsTheRow() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)
        f.keyStore.unavailable = true

        assertFailsWith<CryptoException.KeyringUnavailable> { f.store.findReserved(offer.id, FixtureRemotePeerId) }

        assertEquals(listOf(offer.id), f.store.ids())
        f.keyStore.unavailable = false
        assertEquals(offer.id, f.store.findReserved(offer.id, FixtureRemotePeerId)?.id)
    }

    @Test
    fun finishConsumed_keyringDeleteFails_keepsTheRowAndFinishesOnALaterRun() = runTest {
        val f = fixture()
        val consumed = f.store.offerFor(FixtureRemotePeerId)
        f.database.cryptoQueries.markOneTimePreKeyConsumed(consumed.id)
        f.keyStore.failDeletes = true

        f.store.finishConsumed()

        assertEquals(listOf(consumed.id), f.store.ids())
        assertNotNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(consumed.id)))

        f.keyStore.failDeletes = false
        f.store.finishConsumed()

        assertTrue(f.store.ids().isEmpty())
        assertNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(consumed.id)))
    }

    @Test
    fun forgetPeer_keyringDeleteFails_keepsTheRowAndFinishesOnALaterRun() = runTest {
        val f = fixture()
        val offer = f.store.offerFor(FixtureRemotePeerId)
        f.keyStore.failDeletes = true

        f.store.forgetPeer(FixtureRemotePeerId)

        assertEquals(listOf(offer.id), f.store.ids())

        f.keyStore.failDeletes = false
        f.store.forgetPeer(FixtureRemotePeerId)

        assertTrue(f.store.ids().isEmpty())
        assertNull(f.keyStore.getKey(KeySlot.OneTimePreKeyPrivate(offer.id)))
    }
}
