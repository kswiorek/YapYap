package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.protocol.identity.SignedPreKeyId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DefaultKeyStoreIntegrationTest {

    @Test
    fun putKey_then_getKey_roundTrip() = runTest {
        val store = defaultStore(serviceName = "yapyap.test.pk")
        val ref = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("device-local-signing"))
        val material = byteArrayOf(0x01, 0x02, 0x03, 0x04)

        store.putKey(ref, material)

        assertContentEquals(material, store.getKey(ref))
    }

    @Test
    fun getKey_returnsNullWhenEntryMissing() = runTest {
        val store = defaultStore(serviceName = "yapyap.test.pk.miss")
        val ref = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("missing"))

        assertNull(store.getKey(ref))
    }

    @Test
    fun deleteKey_removesEntry_andIsIdempotentWhenMissing() = runTest {
        val backing = mutableMapOf<Pair<String, String>, String>()
        val store = defaultStore(serviceName = "yapyap.test.pk.delete", backing = backing)
        val ref = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("device-local-signing"))
        val otherRef = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("other-key"))
        val material = byteArrayOf(0x0A, 0x0B)

        store.putKey(ref, material)
        store.putKey(otherRef, byteArrayOf(0x0C))

        store.deleteKey(ref)

        assertNull(store.getKey(ref))
        assertContentEquals(byteArrayOf(0x0C), store.getKey(otherRef))
        assertEquals(1, backing.size)
        store.deleteKey(ref)
    }

    @Test
    fun deleteAll_pushGatewaySecrets_removedUnderTheirKeyringNames() = runTest {
        val backing = mutableMapOf<Pair<String, String>, String>()
        val store = defaultStore(serviceName = "yapyap.test.push", backing = backing)
        store.putKey(KeySlot.PushGatewayFcmServiceAccount, byteArrayOf(0x01))
        store.putKey(KeySlot.PushGatewayVapidPrivate, byteArrayOf(0x02))
        // Pins the keyring account names a gateway looks its secrets up by.
        assertEquals(
            setOf("push:yapyap:gateway:fcm:service_account", "push:yapyap:gateway:vapid:private"),
            backing.keys.map { it.second }.toSet(),
        )

        store.deleteAll()

        assertEquals(emptyMap(), backing)
    }

    @Test
    fun masterKeyProvider_secondCall_returnsSameMaterial() = runTest {
        val backing = mutableMapOf<Pair<String, String>, String>()
        val store = defaultStore(serviceName = "yapyap.test.mk", backing = backing)
        val provider = DefaultMasterKeyProvider(
            keyStore = store,
            crypto = DefaultCryptoProvider(random = Random(1)),
        )

        val first = provider.getOrCreate()
        val second = DefaultMasterKeyProvider(
            keyStore = store,
            crypto = DefaultCryptoProvider(random = Random(2)),
        ).getOrCreate()

        assertEquals(DefaultMasterKeyProvider.DEFAULT_KEY_SIZE_BYTES, first.size)
        assertContentEquals(first, second)
        assertEquals(1, backing.size)
    }

    @Test
    fun masterKeyProvider_persistsDeterministicBytes_whenCryptoRandomIsFixed() = runTest {
        val store = defaultStore(serviceName = "yapyap.test.mk.det")
        val seed = 0xA5
        val keySize = 16
        val expected = DefaultCryptoProvider(random = Random(seed)).randomBytes(keySize)

        val key = DefaultMasterKeyProvider(
            keyStore = store,
            crypto = DefaultCryptoProvider(random = Random(seed)),
            slot = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("slot")),
            keySizeBytes = keySize,
        ).getOrCreate()

        assertEquals(keySize, key.size)
        assertContentEquals(expected, key)
    }

    private fun defaultStore(
        serviceName: String,
        backing: MutableMap<Pair<String, String>, String> = mutableMapOf(),
    ): DefaultKeyStore =
        DefaultKeyStore(
            serviceName = serviceName,
            sessionFactory = MapBackedKeyringSessionFactory(backing),
        )
}
