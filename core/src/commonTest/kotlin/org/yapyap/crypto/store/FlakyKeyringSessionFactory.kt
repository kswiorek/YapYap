package org.yapyap.crypto.store

/**
 * [MapBackedKeyringSessionFactory] behaving like an OS keyring: deleting a missing entry throws,
 * and while [reachable] is false every call throws, as a locked or absent keyring service does.
 */
internal class FlakyKeyringSessionFactory(
    val storage: MutableMap<Pair<String, String>, String> = mutableMapOf(),
) : KeyringSessionFactory {

    var reachable: Boolean = true

    override fun open(): KeyringSession =
        object : KeyringSession {
            override fun setPassword(serviceName: String, accountName: String, secret: String) {
                requireReachable()
                storage[serviceName to accountName] = secret
            }

            override fun getPassword(serviceName: String, accountName: String): String {
                requireReachable()
                return storage[serviceName to accountName] ?: error("no password")
            }

            override fun deletePassword(serviceName: String, accountName: String) {
                requireReachable()
                storage.remove(serviceName to accountName) ?: error("no password")
            }

            override fun close() {}
        }

    private fun requireReachable() {
        check(reachable) { "keyring unreachable" }
    }
}
