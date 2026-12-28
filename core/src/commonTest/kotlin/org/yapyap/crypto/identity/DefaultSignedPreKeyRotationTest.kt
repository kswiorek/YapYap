package org.yapyap.crypto.identity

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.CryptoSessionConfig
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.protocol.identity.SignedPreKeyId
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.InMemoryKeyStore
import org.yapyap.testfixtures.TestIdentityStack
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

class DefaultSignedPreKeyRotationTest {

    private class Rig(
        val clock: FakeClock,
        val store: DefaultIdentityStore,
        val keys: InMemoryKeyStore,
        val rotation: DefaultSignedPreKeyRotation,
        val activeId: SignedPreKeyId,
    ) {
        suspend fun statuses(): Map<SignedPreKeyId, SignedPreKeyStatus> =
            store.getLocalSignedPreKeys().associate { it.preKey.id to it.status }
    }

    private val config = CryptoSessionConfig(
        signedPreKeyRotation = 30.days,
        retiredSignedPreKeyRetention = 7.days,
    )

    private val opened = mutableListOf<TestStores>()

    @AfterTest
    fun closeStores() = opened.forEach { it.close() }

    private suspend fun rig(provisionDevice: Boolean = true): Rig {
        val clock = FakeClock(epochSeconds(1_000_000L))
        val crypto = DefaultCryptoProvider()
        val store = TestStores(clock).also { opened += it }.identity
        val keys = InMemoryKeyStore()
        val stack = TestIdentityStack(crypto, store, keys)
        val provisioning = DefaultIdentityProvisioning(crypto, store, keys, stack, stack, clock)
        var activeId = SignedPreKeyId("none")
        if (provisionDevice) {
            provisioning.createNewAccountIdentity(displayName = "Rotation User")
            activeId = checkNotNull(provisioning.createNewDeviceIdentity().signedPreKey).id
        }
        val rotation = DefaultSignedPreKeyRotation(store, provisioning, keys, MutableStateFlow(config), clock)
        return Rig(clock, store, keys, rotation, activeId)
    }

    @Test
    fun dueForPublication_beforeRotationPeriod_returnsNullAndProvisionsNothing() = runTest {
        val rig = rig()
        rig.clock.advanceBy(29.days)

        assertNull(rig.rotation.dueForPublication())
        assertEquals(mapOf(rig.activeId to SignedPreKeyStatus.ACTIVE), rig.statuses())
    }

    @Test
    fun dueForPublication_afterRotationPeriod_provisionsPendingKey() = runTest {
        val rig = rig()
        rig.clock.advanceBy(30.days + 1.seconds)

        val due = assertNotNull(rig.rotation.dueForPublication())

        assertNotEquals(rig.activeId, due.id)
        assertEquals(SignedPreKeyStatus.PENDING, rig.statuses().getValue(due.id))
        assertEquals(SignedPreKeyStatus.ACTIVE, rig.statuses().getValue(rig.activeId))
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(due.id)))
    }

    @Test
    fun dueForPublication_unpublishedPending_isReturnedAgainWithoutProvisioningAnother() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val first = assertNotNull(rig.rotation.dueForPublication())

        val second = assertNotNull(rig.rotation.dueForPublication())

        assertEquals(first.id, second.id)
        assertEquals(2, rig.store.getLocalSignedPreKeys().size)
    }

    @Test
    fun dueForPublication_publishedPending_isHeldBackUntilARotationPeriodHasPassed() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val pending = assertNotNull(rig.rotation.dueForPublication())
        rig.rotation.markPublished(pending.id)

        rig.clock.advanceBy(29.days)
        assertNull(rig.rotation.dueForPublication())

        rig.clock.advanceBy(1.days + 1.seconds)
        assertEquals(pending.id, rig.rotation.dueForPublication()?.id)
        assertEquals(2, rig.store.getLocalSignedPreKeys().size)
    }

    @Test
    fun markPublished_recordsTheCurrentTime() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val pending = assertNotNull(rig.rotation.dueForPublication())
        rig.clock.advanceBy(5.seconds)

        rig.rotation.markPublished(pending.id)

        val row = rig.store.getLocalSignedPreKeys().single { it.preKey.id == pending.id }
        assertEquals(rig.clock.now(), row.publishedAt)
    }

    @Test
    fun dueForPublication_afterTheFoldActivatedTheNewKey_countsFromItsActivation() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val pending = assertNotNull(rig.rotation.dueForPublication())
        rig.rotation.markPublished(pending.id)
        rig.store.setDeviceSignedPreKey(pending)

        rig.clock.advanceBy(29.days)
        assertNull(rig.rotation.dueForPublication())

        rig.clock.advanceBy(2.days)
        val next = assertNotNull(rig.rotation.dueForPublication())
        assertNotEquals(pending.id, next.id)
    }

    @Test
    fun dueForPublication_withoutLocalKeys_returnsNull() = runTest {
        val rig = rig(provisionDevice = false)
        rig.clock.advanceBy(365.days)

        assertNull(rig.rotation.dueForPublication())
    }

    @Test
    fun pruneRetired_deletesRetiredKeyOnlyPastRetention() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val next = assertNotNull(rig.rotation.dueForPublication())
        rig.store.setDeviceSignedPreKey(next)

        rig.clock.advanceBy(7.days - 1.seconds)
        rig.rotation.pruneRetired()
        assertEquals(SignedPreKeyStatus.RETIRED, rig.statuses()[rig.activeId])
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(rig.activeId)))

        rig.clock.advanceBy(2.seconds)
        rig.rotation.pruneRetired()
        assertNull(rig.statuses()[rig.activeId])
        assertNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(rig.activeId)))
    }

    @Test
    fun pruneRetired_neverDeletesActiveOrPendingKeys() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val pending = assertNotNull(rig.rotation.dueForPublication())

        rig.clock.advanceBy(365.days)
        rig.rotation.pruneRetired()

        assertEquals(
            mapOf(rig.activeId to SignedPreKeyStatus.ACTIVE, pending.id to SignedPreKeyStatus.PENDING),
            rig.statuses(),
        )
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(rig.activeId)))
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(pending.id)))
    }

    @Test
    fun pruneRetired_keepsTheNewActiveKeyAfterDeletingTheRetiredOne() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val next = assertNotNull(rig.rotation.dueForPublication())
        rig.store.setDeviceSignedPreKey(next)
        rig.clock.advanceBy(8.days)

        rig.rotation.pruneRetired()

        assertEquals(mapOf(next.id to SignedPreKeyStatus.ACTIVE), rig.statuses())
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(next.id)))
    }

    @Test
    fun pruneRetired_keyringDeleteFails_keepsTheRowAndFinishesOnALaterRun() = runTest {
        val rig = rig()
        rig.clock.advanceBy(31.days)
        val next = assertNotNull(rig.rotation.dueForPublication())
        rig.store.setDeviceSignedPreKey(next)
        rig.clock.advanceBy(8.days)
        rig.keys.failDeletes = true

        rig.rotation.pruneRetired()

        assertEquals(SignedPreKeyStatus.RETIRED, rig.statuses()[rig.activeId])
        assertNotNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(rig.activeId)))

        rig.keys.failDeletes = false
        rig.rotation.pruneRetired()

        assertNull(rig.statuses()[rig.activeId])
        assertNull(rig.keys.getKey(KeySlot.SignedPreKeyPrivate(rig.activeId)))
    }
}
