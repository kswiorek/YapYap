package org.yapyap.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.yapyap.crypto.store.KeyringSession
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.crypto.store.keyringServiceName
import org.yapyap.crypto.store.validateKeyringNamespace
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android's keyring. Each secret is sealed with AES-256-GCM under one key held by AndroidKeyStore (it never leaves
 * the keystore, nor the device) and kept in its own file under [directory], which is outside the data directory and
 * never backed up (`noBackupFilesDir`). The entry's service and account name are the AAD, so an entry moved to
 * another name does not open.
 *
 * Like the desktop keyrings, reading an entry that is not there throws; deleting one is a no-op.
 */
internal class AndroidKeystoreKeyringSessionFactory(
    private val directory: File,
    private val keyringNamespace: String? = null,
) : KeyringSessionFactory {
    init {
        validateKeyringNamespace(keyringNamespace)
    }

    override fun open(): KeyringSession = object : KeyringSession {
        override fun setPassword(serviceName: String, accountName: String, secret: String) {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
                cipher.updateAAD(aad(service, accountName))
                val sealed = cipher.iv + cipher.doFinal(secret.encodeToByteArray())
                val file = entry(service, accountName)
                file.baseFile.parentFile?.mkdirs()
                val out = file.startWrite()
                try {
                    out.write(sealed)
                    file.finishWrite(out)
                } catch (e: Exception) {
                    file.failWrite(out)
                    throw e
                }
            }
        }

        override fun getPassword(serviceName: String, accountName: String): String {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                // Throws FileNotFoundException when there is no entry; restores one whose write was interrupted.
                val sealed = entry(service, accountName).readFully()
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
                cipher.updateAAD(aad(service, accountName))
                return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES).decodeToString()
            }
        }

        override fun deletePassword(serviceName: String, accountName: String) {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                entry(service, accountName).delete()
            }
        }

        override fun close() = Unit
    }

    /** One file per entry, named by the hex of its service and account names (account names hold colons). */
    private fun entry(service: String, accountName: String): AtomicFile =
        AtomicFile(File(directory, "${hex(service)}-${hex(accountName)}"))

    private fun hex(name: String): String = name.encodeToByteArray().toHexString()

    private fun aad(service: String, accountName: String): ByteArray = "$service\u0000$accountName".encodeToByteArray()

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "org.yapyap.keyring"
        const val TRANSFORMATION = "AES/GCM/NoPadding"

        // AndroidKeyStore picks the IV itself: GCM's 12 bytes.
        const val IV_BYTES = 12
        const val TAG_BITS = 128

        // One process-wide lock: two sessions creating the key at once would each store one under the same alias,
        // and entries sealed under the first would never open again.
        val lock = Any()

        fun wrappingKey(): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as SecretKey?)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }
    }
}
