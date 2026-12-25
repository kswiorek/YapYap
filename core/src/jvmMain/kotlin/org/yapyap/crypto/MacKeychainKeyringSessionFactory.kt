package org.yapyap.crypto

import org.yapyap.crypto.store.KeyringSession
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.crypto.store.keyringServiceName
import org.yapyap.crypto.store.validateKeyringNamespace
import pt.davidafsilva.apple.OSXKeychain

/**
 * macOS's keyring: all entries of a service in one Keychain item. macOS asks the user about each item separately, and
 * asks again after every update, since an ad-hoc signed build is a new app to it; one item is one prompt.
 *
 * Versions before this one kept an item per entry. Such an entry is moved into the shared item when it is first read.
 *
 * The items are kept in memory once read, so a user who picks "Allow" rather than "Always Allow" is asked once per
 * start. A refused or failed read throws and is not remembered; nothing is written over an item that was not read.
 *
 * Reading an entry that is not there throws, like the other desktop keyrings.
 */
internal class MacKeychainKeyringSessionFactory(
    private val keyringNamespace: String? = null,
    private val keychain: MacKeychain = SystemMacKeychain,
) : KeyringSessionFactory {
    init {
        validateKeyringNamespace(keyringNamespace)
    }

    private val lock = Any()

    /** The entries of each service read so far, account name to secret. */
    private val loaded = mutableMapOf<String, Map<String, String>>()

    override fun open(): KeyringSession = object : KeyringSession {
        override fun setPassword(serviceName: String, accountName: String, secret: String) {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                save(service, entries(service) + (accountName to secret))
                deleteOwnItem(service, accountName)
            }
        }

        override fun getPassword(serviceName: String, accountName: String): String {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                val entries = entries(service)
                entries[accountName]?.let { return it }
                val secret = keychain.find(service, accountName)
                    ?: throw NoSuchElementException("No Keychain entry for $service/$accountName")
                // A move that fails leaves the old item, to be tried again at the next read.
                runCatching { save(service, entries + (accountName to secret)) }
                    .onSuccess { deleteOwnItem(service, accountName) }
                return secret
            }
        }

        override fun deletePassword(serviceName: String, accountName: String) {
            val service = keyringServiceName(serviceName, keyringNamespace)
            synchronized(lock) {
                val entries = entries(service)
                if (accountName in entries) {
                    save(service, entries - accountName)
                    deleteOwnItem(service, accountName)
                } else {
                    keychain.delete(service, accountName)
                }
            }
        }

        override fun close() = Unit
    }

    private fun entries(service: String): Map<String, String> =
        loaded.getOrPut(service) { keychain.find(service, SHARED_ITEM)?.let(::decode).orEmpty() }

    private fun save(service: String, entries: Map<String, String>) {
        // The Keychain library silently skips an empty secret, which would leave the last entry in place.
        if (entries.isEmpty()) keychain.delete(service, SHARED_ITEM) else keychain.save(service, SHARED_ITEM, encode(entries))
        loaded[service] = entries
    }

    /** Removes the item an older version kept for this entry. Usually there is none, which the Keychain reports as an error. */
    private fun deleteOwnItem(service: String, accountName: String) {
        runCatching { keychain.delete(service, accountName) }
    }

    /** One line per entry: the account name and the secret, each as hex. */
    private fun encode(entries: Map<String, String>): String =
        entries.entries.joinToString("\n") { (account, secret) ->
            "${account.encodeToByteArray().toHexString()} ${secret.encodeToByteArray().toHexString()}"
        }

    private fun decode(text: String): Map<String, String> =
        text.lines().associate { line ->
            val fields = line.split(' ')
            check(fields.size == 2) { "Malformed line in the Keychain item" }
            val (account, secret) = fields.map { it.hexToByteArray().decodeToString() }
            account to secret
        }

    private companion object {
        /** The shared item's account name; it must never change (installed devices look their keys up by it). */
        const val SHARED_ITEM = "yapyap:keys"
    }
}

/** The Keychain's generic password items. Every call throws when the Keychain refuses or cannot answer. */
internal interface MacKeychain {
    /** The item's secret, or null when there is no such item. The user may be asked to allow it. */
    fun find(service: String, account: String): String?

    /** Creates the item or replaces its secret, which must not be empty. */
    fun save(service: String, account: String, secret: String)

    /** Deletes the item without reading it, so the user is not asked; throws when there is none. */
    fun delete(service: String, account: String)
}

private object SystemMacKeychain : MacKeychain {
    private val keychain: OSXKeychain by lazy { OSXKeychain.getInstance() }

    override fun find(service: String, account: String): String? =
        keychain.findGenericPassword(service, account).orElse(null)

    override fun save(service: String, account: String, secret: String) =
        keychain.modifyGenericPassword(service, account, secret)

    override fun delete(service: String, account: String) = keychain.deleteGenericPassword(service, account)
}
