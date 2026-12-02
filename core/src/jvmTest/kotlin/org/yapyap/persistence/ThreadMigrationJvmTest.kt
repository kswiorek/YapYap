package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** Undoes 8.sqm and then 7.sqm on a store created at today's schema: the thread index and the mirrored columns go. */
internal fun revertThreadMigration(driver: SqlDriver) {
    revertDecodeStateMigration(driver)
    listOf(
        "DROP INDEX messages_thread_display_order_idx",
        "ALTER TABLE messages DROP COLUMN reply_to",
        "ALTER TABLE messages DROP COLUMN thread_root",
        "ALTER TABLE messages DROP COLUMN thread_name",
    ).forEach { driver.execute(null, it, 0) }
}

/**
 * Upgrade path for 7.sqm: a store before it (user_version 7) gains the reply and thread columns (null on the rows
 * it holds) and the thread page index, in exactly the shape a fresh store creates.
 */
class ThreadMigrationJvmTest {

    private fun factory(path: String) = DatabaseFactory(object : DriverFactory {
        override fun createDriver() = SingleConnectionJdbcDriver("jdbc:sqlite:file:$path?foreign_keys=on")
    })

    private fun tempDb(name: String) =
        Files.createTempDirectory("yapyap-thread-migration").resolve(name).toString().replace('\\', '/')

    @Test
    fun versionSevenStore_migratesToTheFreshMessagesShape() = runTest {
        val migratedPath = tempDb("migrated.db")
        val messageId = Uuid.random().toHexString()
        factory(migratedPath).createConnection().let { connection ->
            val driver = connection.driver
            revertThreadMigration(driver)
            fun exec(sql: String) = driver.execute(null, sql, 0)
            val roomId = Uuid.random().toHexString()
            exec("INSERT INTO rooms (room_id, space_id, type, name) VALUES ('$roomId', NULL, 'TEXT_CHANNEL', 'r')")
            exec(
                "INSERT INTO messages (message_id, room_id, sender_account_id, author_device_id, " +
                        "verification_state, created_at_epoch_seconds, payload_type, message_payload, " +
                        "is_orphaned, ancestry_complete) VALUES ('$messageId', '$roomId', " +
                        "'acc', 'dev', 'VERIFIED', 0, 'TEXT', X'00', 0, 1)",
            )
            exec("PRAGMA user_version = 7")
            driver.close()
        }

        val fresh = factory(tempDb("fresh.db")).createConnection()
        val migrated = factory(migratedPath).createConnection()
        try {
            val driver = migrated.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))
            assertEquals(shape(fresh.driver), shape(driver), "messages differs from the fresh schema")
            assertEquals(
                listOf(listOf("", "", "")),
                rows(
                    driver,
                    "SELECT reply_to, thread_root, thread_name FROM messages WHERE message_id = '$messageId'",
                    3
                ),
                "an existing row reads as no reply and no thread",
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")
        } finally {
            migrated.driver.close()
            fresh.driver.close()
        }
    }

    /** Columns and indexes (with their columns) of `messages`, as SQLite reports them. */
    private fun shape(driver: SqlDriver): List<List<String>> {
        val indexes = rows(driver, "SELECT name FROM pragma_index_list('messages') ORDER BY name", columns = 1)
        return rows(driver, "PRAGMA table_info(messages)", columns = 6) +
                indexes.flatMap { (index) ->
                    listOf(listOf(index)) + rows(
                        driver,
                        "PRAGMA index_info($index)",
                        columns = 3
                    )
                }
    }

    private fun rows(driver: SqlDriver, sql: String, columns: Int): List<List<String>> =
        driver.executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                val out = mutableListOf<List<String>>()
                while (cursor.next().value) {
                    out += List(columns) { column -> cursor.getString(column).orEmpty() }
                }
                QueryResult.Value(out)
            },
            parameters = 0,
        ).value
}
