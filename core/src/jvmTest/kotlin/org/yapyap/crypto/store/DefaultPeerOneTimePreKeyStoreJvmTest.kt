package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.OpkOffer
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultPeerOneTimePreKeyStoreJvmTest {

    private val crypto = DefaultCryptoProvider()
    private val otherPeer = PeerId("fixtureotherpeeridcccccccccccccccccccccccccccccccccccccccccc")

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private suspend fun newStore(seedOther: Boolean = true): DefaultPeerOneTimePreKeyStore {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        if (seedOther) seedPeerDevice(db, FixtureAccountId, otherPeer)
        return DefaultPeerOneTimePreKeyStore(db, FakeClock(epochSeconds(1_000L)))
    }

    private suspend fun newOffer(): OpkOffer {
        val key = crypto.generateEncryptionKeyPair().publicKey
        return OpkOffer(crypto.oneTimePreKeyIdFromPublicKey(key), key)
    }

    @Test
    fun take_storedOffer_returnsItOnceAndKeepsItsIdAsLatest() = runTest {
        val store = newStore()
        val offer = newOffer()
        store.store(FixtureRemotePeerId, offer)

        assertEquals(offer, store.take(FixtureRemotePeerId))
        assertNull(store.take(FixtureRemotePeerId))
        assertEquals(offer.id, store.latestOfferId(FixtureRemotePeerId))
        assertEquals(listOf(FixtureRemotePeerId), store.peers())
    }

    @Test
    fun store_afterTheOfferWasTaken_makesTheNewOfferTakeable() = runTest {
        val store = newStore()
        store.store(FixtureRemotePeerId, newOffer())
        store.take(FixtureRemotePeerId)
        val fresh = newOffer()

        store.store(FixtureRemotePeerId, fresh)

        assertEquals(fresh.id, store.latestOfferId(FixtureRemotePeerId))
        assertEquals(fresh, store.take(FixtureRemotePeerId))
    }

    @Test
    fun latestOfferId_noOffer_returnsNull() = runTest {
        assertNull(newStore().latestOfferId(FixtureRemotePeerId))
    }

    @Test
    fun forget_takenOffer_clearsTheLatestOfferId() = runTest {
        val store = newStore()
        store.store(FixtureRemotePeerId, newOffer())
        store.take(FixtureRemotePeerId)

        store.forget(FixtureRemotePeerId)

        assertNull(store.latestOfferId(FixtureRemotePeerId))
    }

    @Test
    fun take_noOffer_returnsNull() = runTest {
        assertNull(newStore().take(FixtureRemotePeerId))
    }

    @Test
    fun store_secondOfferForThePeer_replacesTheFirst() = runTest {
        val store = newStore()
        val latest = newOffer()
        store.store(FixtureRemotePeerId, newOffer())
        store.store(FixtureRemotePeerId, latest)

        assertEquals(latest, store.take(FixtureRemotePeerId))
        assertNull(store.take(FixtureRemotePeerId))
    }

    @Test
    fun take_onePeer_leavesTheOtherPeersOfferTakeable() = runTest {
        val store = newStore()
        val remoteOffer = newOffer()
        val otherOffer = newOffer()
        store.store(FixtureRemotePeerId, remoteOffer)
        store.store(otherPeer, otherOffer)

        assertEquals(remoteOffer, store.take(FixtureRemotePeerId))
        assertEquals(setOf(FixtureRemotePeerId, otherPeer), store.peers().toSet())
        assertEquals(otherOffer, store.take(otherPeer))
    }

    @Test
    fun peers_listsPeersHoldingAnOffer() = runTest {
        val store = newStore()
        store.store(FixtureRemotePeerId, newOffer())
        store.store(otherPeer, newOffer())

        assertEquals(setOf(FixtureRemotePeerId, otherPeer), store.peers().toSet())
    }

    @Test
    fun forget_removesOnlyThatPeersOffer() = runTest {
        val store = newStore()
        store.store(FixtureRemotePeerId, newOffer())
        store.store(otherPeer, newOffer())

        store.forget(FixtureRemotePeerId)

        assertEquals(listOf(otherPeer), store.peers())
    }

    @Test
    fun store_peerWithoutADeviceRow_failsTheForeignKey() = runTest {
        val store = newStore(seedOther = false)

        assertFailsWith<Exception> { store.store(otherPeer, newOffer()) }
        assertTrue(store.peers().isEmpty())
    }
}
