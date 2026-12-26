package org.yapyap.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MacKeychainKeyringSessionFactoryTest {
    private val keychain = FakeMacKeychain()

    @Test
    fun getPassword_severalEntriesAfterRestart_asksForOneItem() {
        newSession().run {
            setPassword("org.yapyap", "master:key", "one")
            setPassword("org.yapyap", "device:key", "two")
        }
        keychain.prompts.clear()

        val restarted = newSession()

        assertEquals("one", restarted.getPassword("org.yapyap", "master:key"))
        assertEquals("two", restarted.getPassword("org.yapyap", "device:key"))
        assertEquals(listOf("org.yapyap" to "yapyap:keys"), keychain.prompts)
    }

    @Test
    fun getPassword_itemsOfOlderVersion_movedIntoSharedItem() {
        keychain.items["org.yapyap" to "master:key"] = "one"
        keychain.items["org.yapyap" to "device:key"] = "two"

        val session = newSession()
        assertEquals("one", session.getPassword("org.yapyap", "master:key"))
        assertEquals("two", session.getPassword("org.yapyap", "device:key"))

        assertEquals(setOf("org.yapyap" to "yapyap:keys"), keychain.items.keys)
        assertEquals("one", newSession().getPassword("org.yapyap", "master:key"))
        assertEquals("two", newSession().getPassword("org.yapyap", "device:key"))
    }

    @Test
    fun getPassword_moveCannotBeSaved_readsAndKeepsOlderItem() {
        keychain.items["org.yapyap" to "master:key"] = "one"
        keychain.refuseSaves = true

        assertEquals("one", newSession().getPassword("org.yapyap", "master:key"))

        assertEquals("one", keychain.items["org.yapyap" to "master:key"])
    }

    @Test
    fun setPassword_sharedItemRefused_nothingOverwritten() {
        newSession().setPassword("org.yapyap", "master:key", "one")
        val session = newSession()
        keychain.refuseReads = true

        assertFailsWith<IllegalStateException> { session.getPassword("org.yapyap", "master:key") }
        assertFailsWith<IllegalStateException> { session.setPassword("org.yapyap", "master:key", "new") }

        keychain.refuseReads = false
        assertEquals("one", session.getPassword("org.yapyap", "master:key"))
    }

    @Test
    fun deletePassword_lastEntry_goneAfterRestart() {
        newSession().run {
            setPassword("org.yapyap", "master:key", "one")
            deletePassword("org.yapyap", "master:key")
        }

        assertFailsWith<NoSuchElementException> { newSession().getPassword("org.yapyap", "master:key") }
        assertEquals(emptyMap(), keychain.items)
    }

    @Test
    fun deletePassword_itemOfOlderVersion_deletedWithoutPrompt() {
        keychain.items["org.yapyap" to "prekey"] = "one"

        newSession().deletePassword("org.yapyap", "prekey")

        assertEquals(emptyMap(), keychain.items)
        assertEquals(emptyList(), keychain.prompts)
    }

    @Test
    fun setPassword_twoNamespaces_keptApart() {
        newSession("dev-a").setPassword("org.yapyap", "master:key", "one")
        newSession("dev-b").setPassword("org.yapyap", "master:key", "two")

        assertEquals("one", newSession("dev-a").getPassword("org.yapyap", "master:key"))
        assertEquals("two", newSession("dev-b").getPassword("org.yapyap", "master:key"))
    }

    /** A session of a freshly started app: nothing read yet. */
    private fun newSession(namespace: String? = null) = MacKeychainKeyringSessionFactory(namespace, keychain).open()
}

/** Like the real one: reading an existing item is what prompts, and an empty secret is silently not saved. */
private class FakeMacKeychain : MacKeychain {
    val items = mutableMapOf<Pair<String, String>, String>()
    val prompts = mutableListOf<Pair<String, String>>()
    var refuseReads = false
    var refuseSaves = false

    override fun find(service: String, account: String): String? {
        val secret = items[service to account] ?: return null
        prompts += service to account
        check(!refuseReads) { "refused" }
        return secret
    }

    override fun save(service: String, account: String, secret: String) {
        check(!refuseSaves) { "refused" }
        if (secret.isNotEmpty()) items[service to account] = secret
    }

    override fun delete(service: String, account: String) {
        checkNotNull(items.remove(service to account)) { "no such item" }
    }
}
