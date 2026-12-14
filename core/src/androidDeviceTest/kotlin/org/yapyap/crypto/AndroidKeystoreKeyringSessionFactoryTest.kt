package org.yapyap.crypto

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.crypto.store.DefaultKeyStore
import org.yapyap.crypto.store.KeyLookup
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** The Keystore-backed keyring on a device: AndroidKeyStore exists only there. */
class AndroidKeystoreKeyringSessionFactoryTest {
    private val directory =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "keyring-test-${Uuid.random()}")

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun setPassword_getPassword_roundTrip() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            session.setPassword("org.yapyap", "encryption:yapyap:db-master-key:private", "secret")
            assertEquals("secret", session.getPassword("org.yapyap", "encryption:yapyap:db-master-key:private"))
        }
    }

    @Test
    fun getPassword_fromNewFactory_readsStoredEntry() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { it.setPassword("org.yapyap", "slot", "kept") }

        val read = AndroidKeystoreKeyringSessionFactory(directory).open().use { it.getPassword("org.yapyap", "slot") }

        assertEquals("kept", read)
    }

    @Test
    fun setPassword_existingEntry_replacesIt() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            session.setPassword("org.yapyap", "slot", "first")
            session.setPassword("org.yapyap", "slot", "second")
            assertEquals("second", session.getPassword("org.yapyap", "slot"))
        }
    }

    @Test
    fun getPassword_missingEntry_throws() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            assertFails { session.getPassword("org.yapyap", "missing") }
        }
    }

    @Test
    fun deletePassword_removesEntry_andMissingEntryIsNoOp() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            session.setPassword("org.yapyap", "slot", "secret")
            session.deletePassword("org.yapyap", "slot")
            assertFails { session.getPassword("org.yapyap", "slot") }
            session.deletePassword("org.yapyap", "slot")
        }
    }

    @Test
    fun getPassword_otherNamespace_doesNotSeeEntry() {
        AndroidKeystoreKeyringSessionFactory(directory, keyringNamespace = "dev-a").open()
            .use { it.setPassword("org.yapyap", "slot", "a") }

        AndroidKeystoreKeyringSessionFactory(directory, keyringNamespace = "dev-b").open().use { session ->
            assertFails { session.getPassword("org.yapyap", "slot") }
        }
    }

    @Test
    fun getPassword_tamperedEntry_throws() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { it.setPassword("org.yapyap", "slot", "secret") }
        val entry = directory.listFiles()!!.single()
        val bytes = entry.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        entry.writeBytes(bytes)

        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            assertFails { session.getPassword("org.yapyap", "slot") }
        }
    }

    @Test
    fun getPassword_entryCopiedToOtherName_throws() {
        AndroidKeystoreKeyringSessionFactory(directory).open().use { session ->
            session.setPassword("org.yapyap", "slot-a", "a")
            val entryA = directory.listFiles()!!.single()
            session.setPassword("org.yapyap", "slot-b", "b")
            val entryB = directory.listFiles()!!.single { it != entryA }
            entryA.copyTo(entryB, overwrite = true)

            assertFails { session.getPassword("org.yapyap", "slot-b") }
        }
    }

    @Test
    fun defaultKeyStore_onKeystoreKeyring_storesLooksUpAndDeletesKeys() = runBlocking {
        val store = DefaultKeyStore(AndroidKeystoreKeyringSessionFactory(directory))
        val masterKey = ByteArray(32) { it.toByte() }

        store.putKey(KeySlot.DatabaseMasterKey, masterKey)

        assertContentEquals(masterKey, store.getKey(KeySlot.DatabaseMasterKey))
        assertEquals(KeyLookup.Absent, store.lookupKey(KeySlot.DeviceSigningPrivate))
        assertTrue(store.deleteKey(KeySlot.DatabaseMasterKey))
        assertNull(store.getKey(KeySlot.DatabaseMasterKey))
    }
}
