package org.yapyap.crypto

import org.yapyap.crypto.store.KeyringSession
import org.yapyap.crypto.store.KeyringSessionFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * A headless relay's keyring (docs/headless/plan.md §6): one plain file of `(service, account) → secret` entries,
 * kept outside the data directory and readable by its owner only (mode 0600). An unattended board would need an OS
 * keyring's unlock secret on disk anyway; whoever has the whole disk has the keys, while the database encryption still
 * protects a copied data directory alone.
 *
 * Every change rewrites the file atomically: a temporary file beside it is written, synced and renamed over it. Like
 * the OS keyrings, reading an entry that is not there throws; deleting one is a no-op.
 */
internal class FileKeyringSessionFactory(private val file: Path) : KeyringSessionFactory {

    override fun open(): KeyringSession = object : KeyringSession {
        override fun setPassword(serviceName: String, accountName: String, secret: String) {
            synchronized(lock) { write(read() + (Entry(serviceName, accountName) to secret)) }
        }

        override fun getPassword(serviceName: String, accountName: String): String =
            synchronized(lock) {
                read()[Entry(serviceName, accountName)]
                    ?: throw NoSuchElementException("No key file entry for $serviceName/$accountName")
            }

        override fun deletePassword(serviceName: String, accountName: String) {
            synchronized(lock) {
                val entries = read()
                val key = Entry(serviceName, accountName)
                if (key in entries) write(entries - key)
            }
        }

        override fun close() = Unit
    }

    private data class Entry(val service: String, val account: String)

    private val lock = Any()

    /** One line per entry: the service, account and secret, each as hex (names hold colons, secrets anything). */
    private fun read(): Map<Entry, String> {
        if (!Files.exists(file)) return emptyMap()
        return Files.readAllLines(file).filter { it.isNotBlank() }.associate { line ->
            val (service, account, secret) = line.split(' ').also {
                check(it.size == 3) { "Malformed key file line in $file" }
            }.map { String(it.hexToByteArray(), Charsets.UTF_8) }
            Entry(service, account) to secret
        }
    }

    private fun write(entries: Map<Entry, String>) {
        val directory = file.toAbsolutePath().parent
        Files.createDirectories(directory)
        val text = entries.entries.joinToString("") { (entry, secret) ->
            listOf(entry.service, entry.account, secret).joinToString(" ") { it.toByteArray(Charsets.UTF_8).toHexString() } + "\n"
        }
        val temporary = Files.createTempFile(directory, ".keyring", ".tmp")
        try {
            runCatching { Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------")) }
            FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                channel.write(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)))
                channel.force(true)
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }
}
