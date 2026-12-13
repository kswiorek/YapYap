package org.yapyap.persistence

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import kotlinx.io.files.Path
import net.zetetic.database.DatabaseErrorHandler
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import java.io.File

/**
 * The encrypted database on Android: SQLCipher for Android, opened directly ([DatabaseInitializer] creates and
 * migrates the schema itself) with the same passphrase as the desktop's (the master key's hex), WAL and foreign keys
 * on, on one connection.
 */
internal class AndroidEncryptedDriverFactory(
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
        // Opened without the WAL flag, so the pool keeps one connection: each connection would re-run SQLCipher's
        // key derivation, and DatabaseInitializer's pragmas would reach only one of them. A wrong key fails here.
        val database = SQLiteDatabase.openOrCreateDatabase(
            File(databaseFile.toString()),
            masterKey.toHexString().encodeToByteArray(),
            null,
            keepOnCorruption,
            null,
        )
        database.setForeignKeyConstraintsEnabled(true)
        database.query("PRAGMA journal_mode = WAL").use { it.moveToFirst() }
        return AndroidSqliteDriver(database)
    }

    private companion object {
        // SQLCipher's natives, loaded once per process, with this class.
        init {
            System.loadLibrary("sqlcipher")
        }

        /** A database that does not open is never deleted: a wrong key reads as corruption too. */
        val keepOnCorruption = DatabaseErrorHandler { _, _ -> }
    }
}
