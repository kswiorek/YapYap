package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.session.CryptoSessionMeta
import org.yapyap.crypto.e2ee.session.CryptoSessionRecord
import org.yapyap.crypto.e2ee.session.RatchetSessionState
import org.yapyap.crypto.e2ee.session.RatchetSkippedKeyId
import org.yapyap.crypto.e2ee.session.SessionRole
import org.yapyap.crypto.e2ee.session.SessionStatus
import org.yapyap.crypto.e2ee.session.X3dhMode
import org.yapyap.crypto.store.DefaultCryptoSessionStore
import org.yapyap.testfixtures.epochSeconds
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Turns a store created at today's schema back into a version-7 store: restores the epoch-keyed
 * `crypto_sessions` and its skipped keys, and the `one_time_prekeys` pool that 7.sqm drops.
 */
private fun revertCryptoSessionLaneMigration(driver: SqlDriver) {
    revertSignedPreKeyStatusMigration(driver)
    listOf(
        "DROP TABLE crypto_session_skipped_keys",
        "DROP TABLE crypto_sessions",
        """CREATE TABLE crypto_sessions (
            session_id TEXT NOT NULL PRIMARY KEY,
            peer_device_id TEXT NOT NULL,
            canonical INTEGER NOT NULL,
            session_epoch INTEGER NOT NULL,
            session_generation INTEGER NOT NULL DEFAULT 1,
            root_key BLOB NOT NULL,
            send_chain_key BLOB,
            recv_chain_key BLOB,
            send_message_number INTEGER NOT NULL,
            recv_message_number INTEGER NOT NULL,
            previous_send_chain_length INTEGER NOT NULL,
            local_dh_private_key BLOB NOT NULL,
            local_dh_public_key BLOB NOT NULL,
            remote_dh_pub_key BLOB,
            role TEXT NOT NULL,
            x3dh_mode TEXT NOT NULL,
            handshake_spk_id TEXT NOT NULL,
            handshake_opk_id TEXT,
            initiator_ephemeral_private_key BLOB,
            initiator_ephemeral_public_key BLOB,
            offered_opk_id TEXT,
            status TEXT NOT NULL,
            created_at_epoch_seconds INTEGER NOT NULL,
            updated_at_epoch_seconds INTEGER NOT NULL,
            FOREIGN KEY (peer_device_id) REFERENCES devices(device_id)
        )""",
        "CREATE INDEX crypto_sessions_peer_device_idx ON crypto_sessions(peer_device_id)",
        """CREATE UNIQUE INDEX crypto_sessions_peer_epoch_role_gen_idx
            ON crypto_sessions(peer_device_id, session_epoch, role, session_generation)""",
        """CREATE UNIQUE INDEX crypto_sessions_one_canonical_per_epoch
            ON crypto_sessions(peer_device_id, session_epoch) WHERE canonical = 1""",
        """CREATE TABLE crypto_session_skipped_keys (
            session_id TEXT NOT NULL REFERENCES crypto_sessions(session_id) ON DELETE CASCADE,
            dh_public_key BLOB NOT NULL,
            message_number INTEGER NOT NULL,
            message_key BLOB NOT NULL,
            PRIMARY KEY (session_id, dh_public_key, message_number)
        )""",
        "CREATE INDEX crypto_session_skipped_keys_session_idx ON crypto_session_skipped_keys(session_id)",
        """CREATE TABLE one_time_prekeys (
            opk_id TEXT NOT NULL PRIMARY KEY,
            device_id TEXT NOT NULL,
            public_key BLOB NOT NULL,
            status TEXT NOT NULL DEFAULT 'ALLOCATED',
            created_at_epoch_seconds INTEGER NOT NULL,
            offered_at_epoch_seconds INTEGER,
            FOREIGN KEY (device_id) REFERENCES devices(device_id)
        )""",
        "CREATE INDEX one_time_prekeys_device_idx ON one_time_prekeys(device_id)",
        """CREATE INDEX one_time_prekeys_device_status_offered_idx
            ON one_time_prekeys(device_id, status, offered_at_epoch_seconds)""",
        "PRAGMA user_version = 7",
    ).forEach { driver.execute(null, it, 0) }
}

/**
 * Upgrade path for 7.sqm: the epoch-keyed crypto sessions (with their skipped keys) are dropped,
 * `crypto_sessions` is rebuilt as one lane per peer, and the unused OPK pool goes.
 */
class CryptoSessionLaneMigrationJvmTest {

    private fun factory(path: String) = DatabaseFactory(object : DriverFactory {
        override fun createDriver() = SingleConnectionJdbcDriver("jdbc:sqlite:file:$path?foreign_keys=on")
    })

    @Test
    fun versionSevenStore_dropsEpochSessionsAndOpkPool_andStoresNewShape() = runTest {
        val path = Files.createTempDirectory("yapyap-lane-migration").resolve("v.db").toString().replace('\\', '/')
        val peer = FixtureRemotePeerId

        factory(path).createConnection().let { connection ->
            seedLocalAccountAndDevice(connection.database, FixtureAccountId, FixtureDevicePeerId)
            seedPeerDevice(connection.database, FixtureAccountId, peer)
            val driver = connection.driver
            revertCryptoSessionLaneMigration(driver)
            fun exec(sql: String) = driver.execute(null, sql, 0)
            exec(
                "INSERT INTO crypto_sessions VALUES ('old-session', '${peer.id}', 1, 1, 1, X'01', X'02', NULL, " +
                        "1, 1, 0, X'03', X'04', X'05', 'INITIATOR', 'THREE_DH', 'spk-1', NULL, NULL, NULL, " +
                        "'opk-offered', 'ACTIVE', 1000, 2000)",
            )
            exec("INSERT INTO crypto_session_skipped_keys VALUES ('old-session', X'06', 3, X'07')")
            exec(
                "INSERT INTO one_time_prekeys(opk_id, device_id, public_key, status, created_at_epoch_seconds) " +
                        "VALUES ('opk-offered', '${FixtureDevicePeerId.id}', X'08', 'OFFERED', 1000)",
            )
            driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val driver = connection.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))

            val columns = rows(driver, "PRAGMA table_info(crypto_sessions)", columns = 6).map { it[1] }
            assertFalse("session_epoch" in columns)
            assertFalse("offered_opk_id" in columns)
            assertTrue("session_generation" in columns)
            assertEquals(emptyList(), rows(driver, "SELECT session_id FROM crypto_sessions", columns = 1))
            assertEquals(emptyList(), rows(driver, "SELECT session_id FROM crypto_session_skipped_keys", columns = 1))
            assertEquals(
                listOf("one_time_prekeys", "one_time_prekeys_one_reserved_per_peer"),
                rows(driver, "SELECT name FROM sqlite_master WHERE name LIKE 'one_time_prekeys%' ORDER BY name", columns = 1)
                    .map { it[0] },
            )
            assertFalse("device_id" in rows(driver, "PRAGMA table_info(one_time_prekeys)", columns = 6).map { it[1] })
            assertEquals(emptyList(), rows(driver, "SELECT opk_id FROM one_time_prekeys", columns = 1))
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")

            val store = DefaultCryptoSessionStore(connection.database)
            val record = CryptoSessionRecord(
                peerDeviceId = peer,
                canonical = true,
                ratchetState = RatchetSessionState(
                    rootKey = byteArrayOf(0x10),
                    sendChainKey = byteArrayOf(0x20),
                    recvChainKey = null,
                    sendMessageNumber = 1,
                    recvMessageNumber = 0,
                    previousSendChainLength = 0,
                    localDhPrivateKey = byteArrayOf(0x30),
                    localDhPublicKey = byteArrayOf(0x31),
                    remoteDhPublicKey = byteArrayOf(0x32),
                    skippedMessageKeys = mapOf(RatchetSkippedKeyId(byteArrayOf(0x40), messageNumber = 1) to byteArrayOf(0x50)),
                ),
                meta = CryptoSessionMeta(
                    role = SessionRole.INITIATOR,
                    x3dhMode = X3dhMode.THREE_DH,
                    handshakeSpkId = "spk-2",
                    status = SessionStatus.ACTIVE,
                    createdAt = epochSeconds(3_000L),
                    updatedAt = epochSeconds(4_000L),
                ),
            )
            store.save(record)

            val loaded = checkNotNull(store.loadActiveCanonical(peer))
            assertEquals("spk-2", loaded.meta.handshakeSpkId)
            assertEquals(1, loaded.meta.sessionGeneration)
            assertContentEquals(byteArrayOf(0x10), loaded.ratchetState.rootKey)
            assertEquals(1, loaded.ratchetState.skippedMessageKeys.size)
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
