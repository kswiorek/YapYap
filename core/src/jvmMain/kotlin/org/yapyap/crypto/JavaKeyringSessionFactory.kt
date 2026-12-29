package org.yapyap.crypto

import com.github.javakeyring.Keyring
import org.yapyap.config.DesktopOs
import org.yapyap.crypto.store.KeyringSession
import org.yapyap.crypto.store.KeyringSessionFactory
import org.yapyap.crypto.store.keyringServiceName
import org.yapyap.crypto.store.validateKeyringNamespace

/** This desktop's keyring, its entries under [keyringNamespace] when that is set. */
internal fun desktopKeyringSessionFactory(keyringNamespace: String? = null): KeyringSessionFactory =
    if (DesktopOs.current == DesktopOs.MACOS) {
        MacKeychainKeyringSessionFactory(keyringNamespace)
    } else {
        JavaKeyringSessionFactory(keyringNamespace)
    }

/** The keyring of Linux (Secret Service) and Windows (Credential Manager), one entry per secret. */
internal class JavaKeyringSessionFactory(
    private val keyringNamespace: String? = null,
) : KeyringSessionFactory {
    init {
        validateKeyringNamespace(keyringNamespace)
    }
    override fun open(): KeyringSession {
        val keyring = Keyring.create()
        return object : KeyringSession {
            override fun setPassword(serviceName: String, accountName: String, secret: String) {
                keyring.setPassword(keyringServiceName(serviceName, keyringNamespace), accountName, secret)
            }

            override fun getPassword(serviceName: String, accountName: String): String =
                keyring.getPassword(keyringServiceName(serviceName, keyringNamespace), accountName)

            override fun deletePassword(serviceName: String, accountName: String) {
                keyring.deletePassword(keyringServiceName(serviceName, keyringNamespace), accountName)
            }

            override fun close() {
                keyring.close()
            }
        }
    }
}
