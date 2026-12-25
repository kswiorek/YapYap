@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.yapyap.crypto

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import org.yapyap.crypto.store.KeyringSession
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.crypto.store.keyringServiceName
import org.yapyap.crypto.store.validateKeyringNamespace
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.darwin.OSStatus

/**
 * The iPhone's keyring: one generic password per entry in the app's Keychain. An entry is readable from the first
 * unlock after a restart on, so that a background run finds its keys on a locked phone, and never leaves the device,
 * by backup or iCloud. It outlives the app: a deleted app's entries are there again after it is installed again.
 *
 * Like the other keyrings, reading an entry that is not there throws; deleting one is a no-op.
 */
internal class IosKeychainKeyringSessionFactory(
    private val keyringNamespace: String? = null,
) : KeyringSessionFactory {
    init {
        validateKeyringNamespace(keyringNamespace)
    }

    override fun open(): KeyringSession = object : KeyringSession {
        override fun setPassword(serviceName: String, accountName: String, secret: String) {
            val data = nsString(secret).dataUsingEncoding(NSUTF8StringEncoding)
            val updated = withEntry(serviceName, accountName) { entry ->
                withDictionary { changes ->
                    changes.put(kSecValueData, data)
                    CFDictionaryAddValue(changes, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                    SecItemUpdate(entry, changes)
                }
            }
            if (updated != errSecItemNotFound) return requireSuccess("write", updated)
            val added = withEntry(serviceName, accountName) { entry ->
                entry.put(kSecValueData, data)
                CFDictionaryAddValue(entry, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                SecItemAdd(entry, null)
            }
            requireSuccess("add", added)
        }

        override fun getPassword(serviceName: String, accountName: String): String = memScoped {
            val result = alloc<CFTypeRefVar>()
            val status = withEntry(serviceName, accountName) { entry ->
                CFDictionaryAddValue(entry, kSecReturnData, kCFBooleanTrue)
                CFDictionaryAddValue(entry, kSecMatchLimit, kSecMatchLimitOne)
                SecItemCopyMatching(entry, result.ptr)
            }
            requireSuccess("read", status)
            val data = CFBridgingRelease(result.value) as NSData
            checkNotNull(NSString.create(data, NSUTF8StringEncoding)) { "Keychain entry is not text" }.toString()
        }

        override fun deletePassword(serviceName: String, accountName: String) {
            val status = withEntry(serviceName, accountName) { SecItemDelete(it) }
            if (status != errSecItemNotFound) requireSuccess("delete", status)
        }

        override fun close() = Unit
    }

    /** Runs [block] on a query naming one entry. */
    private fun withEntry(
        serviceName: String,
        accountName: String,
        block: (CFMutableDictionaryRef?) -> OSStatus,
    ): OSStatus = withDictionary { entry ->
        CFDictionaryAddValue(entry, kSecClass, kSecClassGenericPassword)
        entry.put(kSecAttrService, nsString(keyringServiceName(serviceName, keyringNamespace)))
        entry.put(kSecAttrAccount, nsString(accountName))
        block(entry)
    }

    private fun withDictionary(block: (CFMutableDictionaryRef?) -> OSStatus): OSStatus {
        val dictionary = CFDictionaryCreateMutable(
            null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr,
        )
        try {
            return block(dictionary)
        } finally {
            CFRelease(dictionary)
        }
    }

    /** The dictionary retains [value] itself, so the reference made to pass it is released at once. */
    private fun CFMutableDictionaryRef?.put(key: CFStringRef?, value: Any?) {
        val retained = CFBridgingRetain(value)
        CFDictionaryAddValue(this, key, retained)
        CFRelease(retained)
    }

    private fun nsString(text: String): NSString = NSString.create(string = text)

    private fun requireSuccess(action: String, status: OSStatus) =
        check(status == errSecSuccess) { "Keychain $action failed with status $status" }
}
