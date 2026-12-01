package org.yapyap.orchestrator.identity

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SignedPreKey
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Signed-prekey lifecycle in the SQL store: local rotation keeps a retired row, a peer keeps one row. */
class DefaultIdentityStoreSignedPreKeyJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val clock = FakeClock(epochSeconds(1_000L))

    private fun spk(device: PeerId, id: String, tag: Byte) = SignedPreKey(
        id = SignedPreKeyId(id),
        deviceId = device,
        publicKey = EncryptionPublicKey(byteArrayOf(tag, tag)),
        signature = byteArrayOf(tag),
    )

    private suspend fun seededStore(): DefaultIdentityStore {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        return DefaultIdentityStore(db, DeviceType.DESKTOP, clock = clock)
    }

    private val local = FixtureDevicePeerId
    private val peer = FixtureRemotePeerId

    @Test
    fun setDeviceSignedPreKey_localDeviceWithoutPendingRow_insertsActiveRow() = runTest {
        val store = seededStore()
        val first = spk(local, "spk-first", 1)

        store.setDeviceSignedPreKey(first)

        assertEquals(first.id, store.getActiveSignedPreKeyForDevice(local)?.id)
        val row = store.getLocalSignedPreKeys().single()
        assertEquals(SignedPreKeyStatus.ACTIVE, row.status)
        assertEquals(clock.now(), row.activatedAt)
        assertNull(row.retiredAt)
    }

    @Test
    fun setDeviceSignedPreKey_localRotation_retiresPreviousAndActivatesPending() = runTest {
        val store = seededStore()
        val old = spk(local, "spk-old", 1)
        val next = spk(local, "spk-next", 2)
        store.setDeviceSignedPreKey(old)
        store.insertPendingSignedPreKey(next, clock.now())
        clock.advanceTo(epochSeconds(5_000L))

        store.setDeviceSignedPreKey(next)

        val byId = store.getLocalSignedPreKeys().associateBy { it.preKey.id }
        assertEquals(SignedPreKeyStatus.RETIRED, byId.getValue(old.id).status)
        assertEquals(epochSeconds(5_000L), byId.getValue(old.id).retiredAt)
        assertEquals(SignedPreKeyStatus.ACTIVE, byId.getValue(next.id).status)
        assertEquals(epochSeconds(5_000L), byId.getValue(next.id).activatedAt)
        assertEquals(next.id, store.getActiveSignedPreKeyForDevice(local)?.id)
        assertEquals(old.publicKey, store.getSignedPreKey(old.id)?.publicKey)
    }

    @Test
    fun setDeviceSignedPreKey_alreadyActive_isNoOp() = runTest {
        val store = seededStore()
        val key = spk(local, "spk-a", 1)
        store.setDeviceSignedPreKey(key)
        val before = store.getLocalSignedPreKeys()
        clock.advanceTo(epochSeconds(9_000L))

        store.setDeviceSignedPreKey(key)

        assertEquals(before, store.getLocalSignedPreKeys())
    }

    @Test
    fun setDeviceSignedPreKey_peerRotation_replacesItsOtherRows() = runTest {
        val store = seededStore()
        val old = spk(peer, "spk-peer-old", 3)
        val next = spk(peer, "spk-peer-next", 4)
        store.setDeviceSignedPreKey(old)

        store.setDeviceSignedPreKey(next)

        assertEquals(listOf(next.id), store.getSignedPreKeyIds(peer))
        assertEquals(next.id, store.getActiveSignedPreKeyForDevice(peer)?.id)
        assertNull(store.getSignedPreKey(old.id))
        assertEquals(emptyList(), store.getLocalSignedPreKeys().filter { it.preKey.deviceId == peer })
    }

    @Test
    fun setDeviceSignedPreKey_unknownDevice_isNoOp() = runTest {
        val store = seededStore()
        val stranger = PeerId("stranger-device")

        store.setDeviceSignedPreKey(spk(stranger, "spk-stranger", 5))

        assertNull(store.getSignedPreKey(SignedPreKeyId("spk-stranger")))
    }

    @Test
    fun setDeviceSignedPreKey_peerRotation_doesNotTouchLocalRows() = runTest {
        val store = seededStore()
        val own = spk(local, "spk-own", 1)
        store.setDeviceSignedPreKey(own)

        store.setDeviceSignedPreKey(spk(peer, "spk-peer", 3))

        assertEquals(own.id, store.getActiveSignedPreKeyForDevice(local)?.id)
        assertEquals(listOf(own.id), store.getLocalSignedPreKeys().map { it.preKey.id })
    }

    @Test
    fun insertPendingSignedPreKey_storesPendingRow_andLeavesActiveOneCurrent() = runTest {
        val store = seededStore()
        val active = spk(local, "spk-active", 1)
        val pending = spk(local, "spk-pending", 2)
        store.setDeviceSignedPreKey(active)

        store.insertPendingSignedPreKey(pending, epochSeconds(2_000L))

        val byId = store.getLocalSignedPreKeys().associateBy { it.preKey.id }
        val row = byId.getValue(pending.id)
        assertEquals(SignedPreKeyStatus.PENDING, row.status)
        assertEquals(epochSeconds(2_000L), row.createdAt)
        assertNull(row.activatedAt)
        assertNull(row.publishedAt)
        assertEquals(active.id, store.getActiveSignedPreKeyForDevice(local)?.id)
    }

    @Test
    fun markSignedPreKeyPublished_pendingRow_recordsPublicationTime() = runTest {
        val store = seededStore()
        val pending = spk(local, "spk-pending", 2)
        store.insertPendingSignedPreKey(pending, clock.now())

        store.markSignedPreKeyPublished(pending.id, epochSeconds(3_000L))

        val row = store.getLocalSignedPreKeys().single()
        assertEquals(SignedPreKeyStatus.PENDING, row.status)
        assertEquals(epochSeconds(3_000L), row.publishedAt)
    }

    @Test
    fun markSignedPreKeyPublished_activeOrRetiredRow_isIgnored() = runTest {
        val store = seededStore()
        val old = spk(local, "spk-old", 1)
        val next = spk(local, "spk-next", 2)
        store.setDeviceSignedPreKey(old)
        store.setDeviceSignedPreKey(next)

        store.markSignedPreKeyPublished(old.id, epochSeconds(3_000L))
        store.markSignedPreKeyPublished(next.id, epochSeconds(3_000L))

        assertEquals(listOf(null, null), store.getLocalSignedPreKeys().sortedBy { it.preKey.id.value }.map { it.publishedAt })
    }

    @Test
    fun deleteLocalSignedPreKey_removesOnlyThatRow() = runTest {
        val store = seededStore()
        val old = spk(local, "spk-old", 1)
        val next = spk(local, "spk-next", 2)
        store.setDeviceSignedPreKey(old)
        store.setDeviceSignedPreKey(next)

        store.deleteLocalSignedPreKey(old.id)

        assertNull(store.getSignedPreKey(old.id))
        assertNotNull(store.getSignedPreKey(next.id))
        assertEquals(listOf(next.id), store.getLocalSignedPreKeys().map { it.preKey.id })
    }

    @Test
    fun setDeviceSignedPreKey_repeatedRotations_keepExactlyOneActiveRowPerDevice() = runTest {
        val store = seededStore()
        repeat(4) { i ->
            store.insertPendingSignedPreKey(spk(local, "spk-local-$i", (i + 1).toByte()), clock.now())
            store.setDeviceSignedPreKey(spk(local, "spk-local-$i", (i + 1).toByte()))
            store.setDeviceSignedPreKey(spk(peer, "spk-peer-$i", (i + 10).toByte()))
        }

        val localRows = store.getLocalSignedPreKeys()
        assertEquals(1, localRows.count { it.status == SignedPreKeyStatus.ACTIVE })
        assertEquals(3, localRows.count { it.status == SignedPreKeyStatus.RETIRED })
        assertEquals(listOf(SignedPreKeyId("spk-peer-3")), store.getSignedPreKeyIds(peer))
    }

    @Test
    fun getLocalSignedPreKeys_withoutLocalDevice_isEmpty() = runTest {
        connection = openMemoryDatabase()
        val store = DefaultIdentityStore(connection!!.database, DeviceType.DESKTOP, clock = clock)

        assertEquals(emptyList(), store.getLocalSignedPreKeys())
    }
}
