package org.yapyap.persistence

import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.io.files.Path
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** SQLCipher for Android on a device: its natives exist only there. */
class AndroidEncryptedDriverFactoryTest {
    private val directory =
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "sqlcipher-test-${Uuid.random()}")
            .apply { mkdirs() }
    private val databaseFile = Path(directory.path, "vault.db")
    private val masterKey = ByteArray(32) { (it + 1).toByte() }

    @AfterTest
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun createConnection_newDatabase_createsSchemaWithForeignKeysAndWal() {
        val connection = DatabaseFactory(AndroidEncryptedDriverFactory(databaseFile, masterKey)).createConnection()
        try {
            assertTrue(connection.created)
            assertTrue(pragma(connection.driver, "user_version").toLong() > 0)
            assertEquals("1", pragma(connection.driver, "foreign_keys"))
            assertEquals("wal", pragma(connection.driver, "journal_mode"))
        } finally {
            connection.driver.close()
        }
    }

    @Test
    fun createConnection_reopenedWithSameKey_keepsSchema() {
        DatabaseFactory(AndroidEncryptedDriverFactory(databaseFile, masterKey)).createConnection().driver.close()

        val reopened = DatabaseFactory(AndroidEncryptedDriverFactory(databaseFile, masterKey)).createConnection()
        try {
            assertFalse(reopened.created)
            assertTrue(pragma(reopened.driver, "user_version").toLong() > 0)
        } finally {
            reopened.driver.close()
        }
    }

    @Test
    fun createDriver_wrongKey_refusesDatabase() {
        DatabaseFactory(AndroidEncryptedDriverFactory(databaseFile, masterKey)).createConnection().driver.close()
        val wrongKey = ByteArray(32) { 7 }

        assertFails { AndroidEncryptedDriverFactory(databaseFile, wrongKey).createDriver() }
        assertTrue(File(databaseFile.toString()).exists(), "a database that does not open is kept")
    }

    private fun pragma(driver: SqlDriver, name: String): String =
        driver.executeQuery(
            identifier = null,
            sql = "PRAGMA $name",
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getString(0).orEmpty() else "") },
            parameters = 0,
        ).value
}
