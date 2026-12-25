package org.yapyap.persistence

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import org.yapyap.testfixtures.TempDirs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SQLCipher as the iOS app links it. */
class IosEncryptedDriverFactoryTest {
    private val tempDirs = TempDirs()
    private val masterKey = ByteArray(32) { (it + 1).toByte() }

    @AfterTest
    fun deleteTempDirs() = tempDirs.deleteAll()

    @Test
    fun createConnection_newDatabase_createsSchemaWithForeignKeysAndWal() = runTest {
        val connection = open(databaseFile())
        try {
            assertTrue(connection.created)
            assertTrue(query(connection.driver, "PRAGMA user_version").toLong() > 0)
            assertEquals("1", query(connection.driver, "PRAGMA foreign_keys"))
            assertEquals("wal", query(connection.driver, "PRAGMA journal_mode"))
        } finally {
            connection.driver.close()
        }
    }

    @Test
    fun createConnection_newDatabase_leavesNothingReadable() = runTest {
        val file = databaseFile()
        val connection = open(file)
        connection.driver.execute(null, "CREATE TABLE secrets (text TEXT NOT NULL)", 0)
        connection.driver.execute(null, "INSERT INTO secrets VALUES ('readable-marker')", 0)

        // The WAL still holds the row; closing moves it into the database.
        val wal = bytes(Path("$file-wal"))
        connection.driver.close()

        assertFalse(bytes(file).startsWith("SQLite format 3"), "the header of a plain SQLite file")
        assertFalse("readable-marker" in bytes(file) || "readable-marker" in wal)
    }

    @Test
    fun createConnection_reopenedWithSameKey_keepsSchema() = runTest {
        val file = databaseFile()
        open(file).driver.close()

        val reopened = open(file)
        try {
            assertFalse(reopened.created)
            assertTrue(query(reopened.driver, "PRAGMA user_version").toLong() > 0)
        } finally {
            reopened.driver.close()
        }
    }

    @Test
    fun createConnection_wrongKey_refusesDatabase() = runTest {
        val file = databaseFile()
        open(file).driver.close()

        assertFails { DatabaseFactory(IosEncryptedDriverFactory(file, ByteArray(32) { 7 })).createConnection() }

        // Kept, and still the right key's.
        open(file).driver.close()
    }

    @Test
    fun createDriver_transactionByHand_isReadBackInsideIt() = runTest {
        val driver = open(databaseFile()).driver
        try {
            driver.execute(null, "CREATE TABLE notes (text TEXT NOT NULL)", 0)
            driver.execute(null, "BEGIN IMMEDIATE", 0)
            driver.execute(null, "INSERT INTO notes VALUES ('new')", 0)

            assertEquals("1", query(driver, "SELECT count(*) FROM notes"))

            driver.execute(null, "ROLLBACK", 0)
            assertEquals("0", query(driver, "SELECT count(*) FROM notes"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun initialize_migrationLeavesForeignKeyViolation_rollsItBack() = runTest {
        val driver = open(databaseFile()).driver
        try {
            driver.execute(null, "PRAGMA user_version = 1", 0)

            assertFails { DatabaseInitializer(ViolatingMigration).initialize(driver) }

            assertEquals("1", query(driver, "PRAGMA user_version"))
            assertEquals("0", query(driver, "SELECT count(*) FROM sqlite_master WHERE name = 'child'"))
            assertEquals("1", query(driver, "PRAGMA foreign_keys"))
        } finally {
            driver.close()
        }
    }

    /** Leaves a row whose parent is missing. */
    private object ViolatingMigration : SqlSchema<QueryResult.Value<Unit>> {
        override val version = 2L

        override fun create(driver: SqlDriver) = error("The store exists")

        override fun migrate(
            driver: SqlDriver,
            oldVersion: Long,
            newVersion: Long,
            vararg callbacks: AfterVersion,
        ): QueryResult.Value<Unit> {
            driver.execute(null, "CREATE TABLE parent (id INTEGER PRIMARY KEY)", 0)
            driver.execute(null, "CREATE TABLE child (parent_id INTEGER REFERENCES parent (id))", 0)
            driver.execute(null, "INSERT INTO child VALUES (7)", 0)
            return QueryResult.Unit
        }
    }

    private fun databaseFile() = Path(tempDirs.create("yapyap-sqlcipher").toString(), "vault.db")

    private fun open(file: Path) = DatabaseFactory(IosEncryptedDriverFactory(file, masterKey)).createConnection()

    /** One character per byte, so that text in the file is found as itself. */
    private fun bytes(file: Path): String =
        SystemFileSystem.source(file).buffered().use { it.readByteArray() }
            .joinToString("") { (it.toInt() and 0xff).toChar().toString() }

    private fun query(driver: SqlDriver, sql: String): String =
        driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0).orEmpty() else "") },
            parameters = 0,
        ).value
}
