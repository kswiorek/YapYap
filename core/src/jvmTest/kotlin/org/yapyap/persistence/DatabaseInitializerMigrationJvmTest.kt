package org.yapyap.persistence

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class DatabaseInitializerMigrationJvmTest {

    private val driver = SingleConnectionJdbcDriver("jdbc:sqlite::memory:")

    @AfterTest
    fun closeDriver() {
        driver.close()
    }

    private class FakeSchema(
        override val version: Long,
        private val onMigrate: (SqlDriver) -> Unit,
    ) : SqlSchema<QueryResult.Value<Unit>> {
        override fun create(driver: SqlDriver): QueryResult.Value<Unit> = QueryResult.Unit

        override fun migrate(
            driver: SqlDriver,
            oldVersion: Long,
            newVersion: Long,
            vararg callbacks: AfterVersion,
        ): QueryResult.Value<Unit> {
            onMigrate(driver)
            return QueryResult.Unit
        }
    }

    private fun exec(sql: String) {
        driver.execute(null, sql, 0)
    }

    private fun scalar(sql: String): Long =
        driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                cursor.next()
                QueryResult.Value(cursor.getLong(0) ?: 0L)
            },
            parameters = 0,
        ).value

    private fun tableExists(name: String): Boolean =
        scalar("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = '$name'") == 1L

    private fun seedVersionOne() {
        exec("CREATE TABLE parent (id INTEGER PRIMARY KEY)")
        exec("CREATE TABLE child (id INTEGER PRIMARY KEY, parent_id INTEGER NOT NULL REFERENCES parent(id))")
        exec("INSERT INTO parent VALUES (1)")
        exec("INSERT INTO child VALUES (1, 1)")
        exec("PRAGMA user_version = 1")
    }

    @Test
    fun initialize_migrationSucceeds_bumpsTheVersionAndKeepsForeignKeysOn() {
        seedVersionOne()
        val schema = FakeSchema(version = 2) { it.execute(null, "CREATE TABLE extra (id INTEGER PRIMARY KEY)", 0) }

        val created = DatabaseInitializer(schema).initialize(driver)

        assertFalse(created)
        assertEquals(2L, scalar("PRAGMA user_version"))
        assertEquals(true, tableExists("extra"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun initialize_migrationThrowsMidway_leavesTheVersionAndSchemaUnchanged() {
        seedVersionOne()
        val schema = FakeSchema(version = 2) {
            it.execute(null, "CREATE TABLE extra (id INTEGER PRIMARY KEY)", 0)
            it.execute(null, "DELETE FROM child", 0)
            error("migration blew up")
        }

        assertFailsWith<IllegalStateException> { DatabaseInitializer(schema).initialize(driver) }

        assertEquals(1L, scalar("PRAGMA user_version"))
        assertFalse(tableExists("extra"))
        assertEquals(1L, scalar("SELECT COUNT(*) FROM child"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun initialize_migrationLeavesAForeignKeyViolation_leavesTheVersionAndSchemaUnchanged() {
        seedVersionOne()
        val schema = FakeSchema(version = 2) {
            it.execute(null, "CREATE TABLE extra (id INTEGER PRIMARY KEY)", 0)
            it.execute(null, "INSERT INTO child VALUES (2, 99)", 0)
        }

        assertFailsWith<IllegalStateException> { DatabaseInitializer(schema).initialize(driver) }

        assertEquals(1L, scalar("PRAGMA user_version"))
        assertFalse(tableExists("extra"))
        assertEquals(1L, scalar("SELECT COUNT(*) FROM child"))
        assertEquals(1L, scalar("PRAGMA foreign_keys"))
    }

    @Test
    fun initialize_afterAFailedMigration_aFixedMigrationRunsFromTheOldVersion() {
        seedVersionOne()
        val failing = FakeSchema(version = 2) {
            it.execute(null, "CREATE TABLE extra (id INTEGER PRIMARY KEY)", 0)
            error("migration blew up")
        }
        assertFailsWith<IllegalStateException> { DatabaseInitializer(failing).initialize(driver) }
        val fixed = FakeSchema(version = 2) { it.execute(null, "CREATE TABLE extra (id INTEGER PRIMARY KEY)", 0) }

        DatabaseInitializer(fixed).initialize(driver)

        assertEquals(2L, scalar("PRAGMA user_version"))
        assertEquals(true, tableExists("extra"))
    }
}
