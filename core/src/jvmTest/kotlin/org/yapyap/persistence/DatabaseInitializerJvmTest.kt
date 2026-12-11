package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The store's version path (guide §4): a new store is created at the current version, and an older
 * one runs the `.sqm` migrations up to it, foreign keys back on afterwards.
 */
class DatabaseInitializerJvmTest {

    private val driver: SqlDriver = JdbcSqliteDriver("jdbc:sqlite::memory:")
    private val initializer = DatabaseInitializer(YapYapDatabase.Schema)

    @AfterTest
    fun close() = driver.close()

    @Test
    fun initialize_newStore_createsSchemaAtCurrentVersion() {
        assertTrue(initializer.initialize(driver))
        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
    }

    @Test
    fun initialize_storeBeforeMetadataTables_migratesThemIn() {
        initializer.initialize(driver)
        dropMarkSchema()
        exec("DROP TABLE media_refs")
        exec("DROP TABLE metadata_entries")
        exec("PRAGMA user_version = 2")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertTrue(tableExists("metadata_entries"))
        assertTrue(tableExists("media_refs"))
        assertEquals(1L, longPragma("foreign_keys"))
    }

    @Test
    fun initialize_storeBeforeMarks_migratesColumnsAndTableIn() {
        initializer.initialize(driver)
        dropMarkSchema()
        exec("PRAGMA user_version = 3")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertTrue(tableExists("message_reactions"))
        for (column in listOf("mark_target", "mark_key", "authorization")) {
            assertTrue(columnExists("messages", column), column)
        }
        assertEquals(1L, longPragma("foreign_keys"))
    }

    @Test
    fun initialize_currentStore_leavesItAsIs() {
        initializer.initialize(driver)
        assertFalse(initializer.initialize(driver))
        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
    }

    private fun dropMarkSchema() {
        exec("DROP TABLE message_reactions")
        exec("DROP INDEX messages_room_mark_idx")
        for (column in listOf("mark_target", "mark_key", "authorization")) {
            exec("ALTER TABLE messages DROP COLUMN $column")
        }
    }

    private fun exec(sql: String) {
        driver.execute(identifier = null, sql = sql, parameters = 0, binders = null)
    }

    private fun longPragma(name: String): Long = driver.executeQuery(
        identifier = null,
        sql = "PRAGMA $name",
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
        binders = null,
    ).value

    private fun tableExists(name: String): Boolean = driver.executeQuery(
        identifier = null,
        sql = "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = '$name'",
        mapper = { cursor -> QueryResult.Value(cursor.next().value && (cursor.getLong(0) ?: 0L) > 0L) },
        parameters = 0,
        binders = null,
    ).value

    private fun columnExists(table: String, column: String): Boolean = driver.executeQuery(
        identifier = null,
        sql = "SELECT count(*) FROM pragma_table_info('$table') WHERE name = '$column'",
        mapper = { cursor -> QueryResult.Value(cursor.next().value && (cursor.getLong(0) ?: 0L) > 0L) },
        parameters = 0,
        binders = null,
    ).value
}
