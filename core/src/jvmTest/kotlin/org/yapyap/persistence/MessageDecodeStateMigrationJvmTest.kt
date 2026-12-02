package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.DecodeState
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.CURRENT_PROJECTION_VERSION
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.encodeNode
import org.yapyap.testfixtures.epochSeconds
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.uuid.Uuid

/** Undoes 8.sqm on a store created at today's schema: the decode state, projection version and body text columns and the search index go. */
internal fun revertDecodeStateMigration(driver: SqlDriver) {
    driver.execute(null, "DROP TABLE message_fts", 0)
    listOf("decode_state", "projection_version", "body_text").forEach { column ->
        driver.execute(null, "ALTER TABLE messages DROP COLUMN $column", 0)
    }
}

/**
 * `messages.decode_state`, `projection_version` and `body_text` (8.sqm, docs/message-storage.md §2, §4): an upgraded
 * store reads every old row as DECODED at projection version 0 (so it is reprojected) in exactly the shape a fresh
 * store creates, and the repository writes UNREADABLE for an opaque node.
 */
class MessageDecodeStateMigrationJvmTest {
    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun factory(path: String) = DatabaseFactory(object : DriverFactory {
        override fun createDriver() = SingleConnectionJdbcDriver("jdbc:sqlite:file:$path?foreign_keys=on")
    })

    private fun tempDb(name: String) =
        Files.createTempDirectory("yapyap-decode-state-migration").resolve(name).toString().replace('\\', '/')

    @Test
    fun versionEightStore_migratesToTheFreshMessagesShape_andOldRowsReadDecoded() = runTest {
        val migratedPath = tempDb("migrated.db")
        val messageId = Uuid.random().toHexString()
        factory(migratedPath).createConnection().let { created ->
            val driver = created.driver
            revertDecodeStateMigration(driver)
            fun exec(sql: String) = driver.execute(null, sql, 0)
            val roomId = Uuid.random().toHexString()
            exec("INSERT INTO rooms (room_id, space_id, type, name) VALUES ('$roomId', NULL, 'TEXT_CHANNEL', 'r')")
            exec(
                "INSERT INTO messages (message_id, room_id, sender_account_id, author_device_id, " +
                        "verification_state, created_at_epoch_seconds, payload_type, message_payload, " +
                        "is_orphaned, ancestry_complete) VALUES ('$messageId', '$roomId', " +
                        "'acc', 'dev', 'VERIFIED', 0, 'TEXT', X'00', 0, 1)",
            )
            exec("PRAGMA user_version = 8")
            driver.close()
        }

        val fresh = factory(tempDb("fresh.db")).createConnection()
        val migrated = factory(migratedPath).createConnection()
        try {
            val driver = migrated.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))
            assertEquals(columns(fresh.driver), columns(driver), "messages differs from the fresh schema")
            assertEquals(
                listOf("DECODED"),
                firstColumn(driver, "SELECT decode_state FROM messages WHERE message_id = '$messageId'"),
            )
            assertEquals(
                listOf("0"),
                firstColumn(driver, "SELECT projection_version FROM messages WHERE message_id = '$messageId'"),
            )
            assertEquals(
                listOf(""),
                firstColumn(driver, "SELECT body_text FROM messages WHERE message_id = '$messageId'"),
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")
        } finally {
            migrated.driver.close()
            fresh.driver.close()
        }
    }

    @Test
    fun insert_opaqueNode_isUnreadable_andOtherNodesAreDecoded() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val roomId = RoomId(Uuid.random())
        seedRoom(db, roomId, name = "decode-state")
        val text = DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = emptyList(),
            createdAt = epochSeconds(1L),
            text = "readable",
            authorSignature = byteArrayOf(1, 2, 3),
        )
        val received = text.copy(messageId = MessageId(Uuid.random()))
            .encodeNode(bodyVersion = 2, body = byteArrayOf(5, 6))
        val opaque = DagPayload.decode(received)

        for (node in listOf(text, opaque)) {
            messages.insert(node, isOrphaned = false, ancestryComplete = true, verificationState = VerificationState.VERIFIED)
        }

        assertEquals(DecodeState.DECODED, db.messageQueries.selectMessageById(text.messageId).executeAsOne().decode_state)
        assertEquals(DecodeState.UNREADABLE, db.messageQueries.selectMessageById(opaque.messageId).executeAsOne().decode_state)
        assertEquals(
            CURRENT_PROJECTION_VERSION.toLong(),
            db.messageQueries.selectMessageById(text.messageId).executeAsOne().projection_version,
        )
        val stored = messages.findById(opaque.messageId)!!.payload
        assertIs<DagPayload.Opaque>(stored)
        assertContentEquals(received, stored.encode())
    }

    private fun columns(driver: SqlDriver): List<List<String>> =
        rows(driver, "PRAGMA table_info(messages)", columns = 6)

    private fun firstColumn(driver: SqlDriver, sql: String): List<String> = rows(driver, sql, columns = 1).map { it.single() }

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
