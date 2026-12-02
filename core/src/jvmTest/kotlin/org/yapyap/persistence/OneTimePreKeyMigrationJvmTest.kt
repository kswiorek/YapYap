package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.crypto.store.DefaultCryptoSessionStore
import org.yapyap.crypto.store.DefaultOneTimePreKeyStore
import org.yapyap.crypto.store.DefaultPeerOneTimePreKeyStore
import org.yapyap.protocol.PeerId
import org.yapyap.testfixtures.InMemoryKeyStore
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Turns a store created at today's schema back into a version-9 store: undoes 9.sqm by dropping
 * the one-time prekey tables and the generation marks (and with them the one-reserved-per-peer index).
 */
internal fun revertOneTimePreKeyMigration(driver: SqlDriver) {
    listOf(
        "DROP INDEX one_time_prekeys_one_reserved_per_peer",
        "DROP TABLE one_time_prekeys",
        "DROP TABLE peer_one_time_prekeys",
        "DROP TABLE crypto_session_generations",
        "PRAGMA user_version = 9",
    ).forEach { driver.execute(null, it, 0) }
}

/** Upgrade path for 9.sqm: per-peer reserved one-time prekeys and the offers peers reserved for us. */
class OneTimePreKeyMigrationJvmTest {

    private fun factory(path: String) = DatabaseFactory(object : DriverFactory {
        override fun createDriver() = SingleConnectionJdbcDriver("jdbc:sqlite:file:$path?foreign_keys=on")
    })

    private val peer = PeerId("peer-device")
    private val other = PeerId("other-device")

    private fun seedVersionNineStore(driver: SqlDriver) {
        revertOneTimePreKeyMigration(driver)
        fun exec(sql: String) = driver.execute(null, sql, 0)
        exec("INSERT INTO accounts(account_id, is_local_account, role, status, display_name) VALUES ('acc', 0, 'MEMBER', 'ACTIVE', 'a')")
        exec(
            "INSERT INTO devices(device_id, is_local_device, account_id, device_type, onion_address, onion_port, " +
                    "signing_pub_key, encryption_pub_key, status, provisional) " +
                    "VALUES ('${peer.id}', 0, 'acc', 'DESKTOP', 'p.onion', 80, X'03', X'04', 'ACTIVE', 0)",
        )
        exec(
            "INSERT INTO devices(device_id, is_local_device, account_id, device_type, onion_address, onion_port, " +
                    "signing_pub_key, encryption_pub_key, status, provisional) " +
                    "VALUES ('${other.id}', 0, 'acc', 'DESKTOP', 'o.onion', 80, X'05', X'06', 'ACTIVE', 0)",
        )
    }

    @Test
    fun versionNineStore_migratesToBothTablesWithTheOneReservedPerPeerIndex() = runTest {
        val path = Files.createTempDirectory("yapyap-opk-migration").resolve("v.db").toString().replace('\\', '/')
        factory(path).createConnection().let { connection ->
            seedVersionNineStore(connection.driver)
            assertEquals(9L, readPragmaUserVersion(connection.driver))
            connection.driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val driver = connection.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))
            assertTrue(YapYapDatabase.Schema.version > 9L)

            assertEquals(
                listOf("opk_id", "reserved_for", "public_key", "status", "created_at_epoch_seconds"),
                rows(driver, "PRAGMA table_info(one_time_prekeys)", columns = 6).map { it[1] },
            )
            assertEquals(
                listOf("peer_device_id", "opk_id", "public_key", "received_at_epoch_seconds", "taken"),
                rows(driver, "PRAGMA table_info(peer_one_time_prekeys)", columns = 6).map { it[1] },
            )
            assertEquals(
                listOf(other.id, peer.id),
                rows(driver, "SELECT device_id FROM devices ORDER BY device_id", columns = 1).map { it[0] },
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")

            fun insertKey(id: String, peerId: PeerId, status: String) = driver.execute(
                null,
                "INSERT INTO one_time_prekeys(opk_id, reserved_for, public_key, status, created_at_epoch_seconds) " +
                        "VALUES ('$id', '${peerId.id}', X'20', '$status', 1)",
                0,
            )
            insertKey("opk-a", peer, "RESERVED")
            insertKey("opk-b", other, "RESERVED")
            insertKey("opk-c", peer, "CONSUMED")
            assertFailsWith<Exception> { insertKey("opk-d", peer, "RESERVED") }
            assertFailsWith<Exception> { insertKey("opk-e", PeerId("missing-device"), "RESERVED") }
            assertFailsWith<Exception> {
                driver.execute(
                    null,
                    "INSERT INTO peer_one_time_prekeys(peer_device_id, opk_id, public_key, received_at_epoch_seconds) " +
                            "VALUES ('missing-device', 'opk-x', X'21', 1)",
                    0,
                )
            }
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check after inserts")
        } finally {
            connection.driver.close()
        }
    }

    @Test
    fun versionNineStore_afterMigration_storesWorkOverTheNewTables() = runTest {
        val path = Files.createTempDirectory("yapyap-opk-migration").resolve("v.db").toString().replace('\\', '/')
        factory(path).createConnection().let { connection ->
            seedVersionNineStore(connection.driver)
            connection.driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val crypto = DefaultCryptoProvider()
            val oneTimePreKeys = DefaultOneTimePreKeyStore(connection.database, InMemoryKeyStore(), crypto)
            val offer = oneTimePreKeys.offerFor(peer)
            assertEquals(offer.id, oneTimePreKeys.findReserved(offer.id, peer)?.id)

            val peerOneTimePreKeys = DefaultPeerOneTimePreKeyStore(connection.database)
            peerOneTimePreKeys.store(peer, offer)
            assertNotNull(peerOneTimePreKeys.take(peer))
        } finally {
            connection.driver.close()
        }
    }

    @Test
    fun versionNineStore_withStoredSessions_seedsTheInitiatorGenerationMarkFromTheirInitiatorRows() = runTest {
        val path = Files.createTempDirectory("yapyap-opk-migration").resolve("v.db").toString().replace('\\', '/')
        factory(path).createConnection().let { connection ->
            seedVersionNineStore(connection.driver)
            fun session(peerId: PeerId, role: String, generation: Int, canonical: Int) = connection.driver.execute(
                null,
                "INSERT INTO crypto_sessions(session_id, peer_device_id, canonical, session_generation, root_key, " +
                        "send_message_number, recv_message_number, previous_send_chain_length, local_dh_private_key, " +
                        "local_dh_public_key, role, x3dh_mode, handshake_spk_id, status, created_at_epoch_seconds, " +
                        "updated_at_epoch_seconds) VALUES ('${peerId.id}#$role#g$generation', '${peerId.id}', $canonical, " +
                        "$generation, X'01', 0, 0, 0, X'02', X'03', '$role', 'THREE_DH', 'spk', 'ACTIVE', 1, 1)",
                0,
            )
            session(peer, "INITIATOR", 1, canonical = 0)
            session(peer, "INITIATOR", 3, canonical = 1)
            session(peer, "RESPONDER", 5, canonical = 0)
            session(other, "RESPONDER", 2, canonical = 1)
            connection.driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val driver = connection.driver
            assertEquals(
                listOf(listOf(peer.id, "3")),
                rows(
                    driver,
                    "SELECT peer_device_id, last_initiator_generation FROM crypto_session_generations ORDER BY peer_device_id",
                    columns = 2,
                ),
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")
            val store = DefaultCryptoSessionStore(connection.database)
            assertEquals(4, store.nextInitiatorGeneration(peer))
            assertEquals(1, store.nextInitiatorGeneration(other))
        } finally {
            connection.driver.close()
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
