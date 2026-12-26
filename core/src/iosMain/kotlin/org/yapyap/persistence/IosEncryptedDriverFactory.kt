package org.yapyap.persistence

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.DatabaseManager
import co.touchlab.sqliter.JournalMode
import co.touchlab.sqliter.NO_VERSION_CHECK
import co.touchlab.sqliter.createDatabaseManager
import co.touchlab.sqliter.stringForQuery
import co.touchlab.sqliter.withConnection
import kotlinx.io.files.Path
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent

/**
 * The encrypted database on iOS: SQLCipher, which the app links in place of the system's SQLite, with the same
 * passphrase as the desktop's (the master key's hex), WAL and foreign keys on, on one connection.
 *
 * Plain SQLite ignores the key without an error and would leave the database readable, so opening fails unless the
 * library linked says it is SQLCipher.
 */
internal class IosEncryptedDriverFactory(
    private val databaseFile: Path,
    private val masterKey: ByteArray,
) : DriverFactory {
    override fun createDriver(): SqlDriver {
        AppLog.info(
            component = LogComponent.DATABASE,
            event = LogEvent.DATABASE_INITIALIZED,
            message = "Opening encrypted SQLCipher database",
            fields = mapOf("databaseFile" to databaseFile),
        )
        requireSqlCipher()
        val manager = createDatabaseManager(
            // DatabaseInitializer owns the schema and `user_version`: the native driver leaves both alone.
            DatabaseConfiguration(
                name = databaseFile.name,
                version = NO_VERSION_CHECK,
                create = {},
                journalMode = JournalMode.WAL,
                extendedConfig = DatabaseConfiguration.Extended(
                    foreignKeyConstraints = true,
                    basePath = databaseFile.parent.toString(),
                ),
                encryptionConfig = DatabaseConfiguration.Encryption(key = masterKey.toHexString()),
            ),
        )
        return NativeSqliteDriver(OneConnection(manager))
    }

    /** Checked on a database in memory, before the file is created or touched. */
    private fun requireSqlCipher() {
        val manager = createDatabaseManager(
            DatabaseConfiguration(name = null, inMemory = true, version = NO_VERSION_CHECK, create = {}),
        )
        val version = manager.withConnection { connection ->
            runCatching { connection.stringForQuery("PRAGMA cipher_version") }.getOrNull()
        }
        check(!version.isNullOrBlank()) { "SQLCipher is not linked: the database would not be encrypted" }
    }

    /**
     * Has the driver keep a single connection, which it does for a database it takes for one in memory. By default it
     * reads outside a transaction on a second one: every connection repeats SQLCipher's key derivation, and what
     * [DatabaseInitializer] checks inside a transaction it opened itself would be read from before it.
     */
    private class OneConnection(private val manager: DatabaseManager) : DatabaseManager by manager {
        override val configuration: DatabaseConfiguration = manager.configuration.copy(name = null, inMemory = true)
    }
}
