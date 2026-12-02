package org.yapyap.crypto.store

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.protocol.identity.SignedPreKeyId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class DefaultKeyStoreLookupTest {

    private val slot = KeySlot.SignedPreKeyPrivate(SignedPreKeyId("lookup-slot"))
    private val master = byteArrayOf(9, 9, 9)

    private class Fixture(val keyring: FlakyKeyringSessionFactory, val store: DefaultKeyStore)

    private suspend fun fixture(withMasterKey: Boolean = true): Fixture {
        val keyring = FlakyKeyringSessionFactory()
        val store = DefaultKeyStore(keyring)
        if (withMasterKey) store.putKey(KeySlot.DatabaseMasterKey, master)
        return Fixture(keyring, store)
    }

    @Test
    fun lookupKey_storedKey_isFound() = runTest {
        val f = fixture()
        f.store.putKey(slot, byteArrayOf(1, 2, 3))

        val lookup = assertIs<KeyLookup.Found>(f.store.lookupKey(slot))

        assertContentEquals(byteArrayOf(1, 2, 3), lookup.key)
    }

    @Test
    fun lookupKey_missingKeyWhileTheKeyringAnswers_isAbsent() = runTest {
        val f = fixture()

        assertEquals(KeyLookup.Absent, f.store.lookupKey(slot))
    }

    @Test
    fun lookupKey_keyringUnreachable_isUnavailable() = runTest {
        val f = fixture()
        f.store.putKey(slot, byteArrayOf(1))
        f.keyring.reachable = false

        assertEquals(KeyLookup.Unavailable, f.store.lookupKey(slot))
    }

    @Test
    fun lookupKey_missingKeyAndNoMasterKeyToProveTheKeyringAnswers_isUnavailable() = runTest {
        val f = fixture(withMasterKey = false)

        assertEquals(KeyLookup.Unavailable, f.store.lookupKey(slot))
    }

    @Test
    fun lookupKey_missingMasterKeySlot_isUnavailable() = runTest {
        val f = fixture(withMasterKey = false)

        assertEquals(KeyLookup.Unavailable, f.store.lookupKey(KeySlot.DatabaseMasterKey))
    }

    @Test
    fun getKey_keyringUnreachable_returnsNullLikeAMiss() = runTest {
        val f = fixture()
        f.store.putKey(slot, byteArrayOf(1))
        f.keyring.reachable = false

        assertEquals(null, f.store.getKey(slot))
    }

    @Test
    fun deleteKey_storedKey_returnsTrueAndRemovesIt() = runTest {
        val f = fixture()
        f.store.putKey(slot, byteArrayOf(1))

        assertTrue(f.store.deleteKey(slot))

        assertEquals(KeyLookup.Absent, f.store.lookupKey(slot))
    }

    @Test
    fun deleteKey_confirmedAbsentKey_returnsTrue() = runTest {
        val f = fixture()

        assertTrue(f.store.deleteKey(slot))
    }

    @Test
    fun deleteKey_keyringUnreachable_returnsFalseAndKeepsTheKey() = runTest {
        val f = fixture()
        f.store.putKey(slot, byteArrayOf(1))
        f.keyring.reachable = false

        assertFalse(f.store.deleteKey(slot))

        f.keyring.reachable = true
        assertIs<KeyLookup.Found>(f.store.lookupKey(slot))
    }

    @Test
    fun deleteKey_missingKeyAndNoMasterKeyToProveTheKeyringAnswers_returnsFalse() = runTest {
        val f = fixture(withMasterKey = false)

        assertFalse(f.store.deleteKey(slot))
    }
}
