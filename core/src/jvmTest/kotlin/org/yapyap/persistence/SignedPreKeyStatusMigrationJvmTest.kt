package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.SignedPreKeyStatus
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.identity.SignedPreKeyId
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Turns a store created at today's schema back into a version-8 store, keeping its rows:
 * undoes 8.sqm by restoring `signed_prekeys.is_active` and `devices.current_signed_prekey_id`
 * (set from each device's ACTIVE prekey).
 */
internal fun revertSignedPreKeyStatusMigration(driver: SqlDriver) {
    revertOneTimePreKeyMigration(driver)
    listOf(
        "PRAGMA foreign_keys = OFF",
        """CREATE TABLE devices_v8 (
            device_id TEXT NOT NULL PRIMARY KEY,
            is_local_device INTEGER NOT NULL,
            account_id TEXT NOT NULL,
            device_type TEXT NOT NULL,
            onion_address TEXT NOT NULL,
            onion_port INTEGER NOT NULL,
            signing_pub_key BLOB NOT NULL,
            encryption_pub_key BLOB NOT NULL,
            status TEXT NOT NULL,
            current_signed_prekey_id TEXT,
            provisional INTEGER NOT NULL DEFAULT 0,
            FOREIGN KEY (account_id) REFERENCES accounts(account_id)
        )""",
        """INSERT INTO devices_v8
            SELECT d.device_id, d.is_local_device, d.account_id, d.device_type, d.onion_address, d.onion_port,
                d.signing_pub_key, d.encryption_pub_key, d.status,
                (SELECT s.spk_id FROM signed_prekeys s WHERE s.device_id = d.device_id AND s.status = 'ACTIVE'),
                d.provisional
            FROM devices d""",
        """CREATE TABLE signed_prekeys_v8 (
            spk_id TEXT NOT NULL PRIMARY KEY,
            device_id TEXT NOT NULL,
            public_key BLOB NOT NULL,
            signature BLOB NOT NULL,
            is_active INTEGER NOT NULL DEFAULT 0,
            created_at_epoch_seconds INTEGER NOT NULL,
            FOREIGN KEY (device_id) REFERENCES devices(device_id)
        )""",
        """INSERT INTO signed_prekeys_v8
            SELECT spk_id, device_id, public_key, signature, status = 'ACTIVE', created_at_epoch_seconds
            FROM signed_prekeys""",
        "DROP INDEX signed_prekeys_one_active_per_device",
        "DROP INDEX signed_prekeys_device_idx",
        "DROP TABLE signed_prekeys",
        "DROP INDEX devices_account_idx",
        "DROP TABLE devices",
        "ALTER TABLE devices_v8 RENAME TO devices",
        "ALTER TABLE signed_prekeys_v8 RENAME TO signed_prekeys",
        "CREATE INDEX devices_account_idx ON devices(account_id)",
        "CREATE INDEX signed_prekeys_device_idx ON signed_prekeys(device_id)",
        "CREATE INDEX signed_prekeys_device_active_idx ON signed_prekeys(device_id, is_active)",
        "PRAGMA foreign_keys = ON",
        "PRAGMA user_version = 8",
    ).forEach { driver.execute(null, it, 0) }
}

/**
 * Upgrade path for 8.sqm: signed prekeys gain a status and rotation timestamps, the ACTIVE row
 * replaces `devices.current_signed_prekey_id`, and never-retired inactive rows are dropped.
 */
class SignedPreKeyStatusMigrationJvmTest {

    private fun factory(path: String) = DatabaseFactory(object : DriverFactory {
        override fun createDriver() = SingleConnectionJdbcDriver("jdbc:sqlite:file:$path?foreign_keys=on")
    })

    private val local = PeerId("local-device")
    private val peer = PeerId("peer-device")
    private val bare = PeerId("bare-device")

    private fun seedVersionEightStore(driver: SqlDriver) {
        revertSignedPreKeyStatusMigration(driver)
        fun exec(sql: String) = driver.execute(null, sql, 0)
        exec("INSERT INTO accounts(account_id, is_local_account, role, status, display_name) VALUES ('acc', 0, 'MEMBER', 'ACTIVE', 'a')")
        exec("INSERT INTO devices VALUES ('${local.id}', 1, 'acc', 'DESKTOP', 'l.onion', 80, X'01', X'02', 'ACTIVE', 'spk-current', 0)")
        exec("INSERT INTO devices VALUES ('${peer.id}', 0, 'acc', 'DESKTOP', 'p.onion', 80, X'03', X'04', 'ACTIVE', 'spk-peer', 0)")
        exec("INSERT INTO devices VALUES ('${bare.id}', 0, 'acc', 'DESKTOP', 'b.onion', 80, X'05', X'06', 'ACTIVE', NULL, 0)")
        exec("INSERT INTO signed_prekeys VALUES ('spk-old', '${local.id}', X'10', X'11', 0, 1000)")
        exec("INSERT INTO signed_prekeys VALUES ('spk-current', '${local.id}', X'12', X'13', 1, 2000)")
        exec("INSERT INTO signed_prekeys VALUES ('spk-peer', '${peer.id}', X'14', X'15', 1, 3000)")
        exec("INSERT INTO signed_prekeys VALUES ('spk-peer-stale', '${peer.id}', X'16', X'17', 0, 500)")
    }

    @Test
    fun versionEightStore_keepsActivePrekeysAsActive_andDropsInactiveOnes() = runTest {
        val path = Files.createTempDirectory("yapyap-spk-migration").resolve("v.db").toString().replace('\\', '/')
        val startedAt = System.currentTimeMillis() / 1000

        factory(path).createConnection().let { connection ->
            seedVersionEightStore(connection.driver)
            connection.driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val driver = connection.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))

            val spkRows = rows(
                driver,
                "SELECT spk_id, status, created_at_epoch_seconds, activated_at_epoch_seconds, " +
                        "retired_at_epoch_seconds, published_at_epoch_seconds FROM signed_prekeys ORDER BY spk_id",
                columns = 6,
            )
            assertEquals(listOf("spk-current", "spk-peer"), spkRows.map { it[0] })
            assertEquals(listOf("ACTIVE", "ACTIVE"), spkRows.map { it[1] })
            assertEquals(listOf("2000", "3000"), spkRows.map { it[2] })
            assertTrue(spkRows.all { (it[3].toLongOrNull() ?: 0L) >= startedAt }, "activated_at set to the migration time")
            assertTrue(spkRows.all { it[4].isEmpty() && it[5].isEmpty() })

            val deviceColumns = rows(driver, "PRAGMA table_info(devices)", columns = 6).map { it[1] }
            assertFalse("current_signed_prekey_id" in deviceColumns)
            assertEquals(
                listOf(bare.id, local.id, peer.id),
                rows(driver, "SELECT device_id FROM devices ORDER BY device_id", columns = 1).map { it[0] },
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")

            assertFailsWith<Exception> {
                driver.execute(
                    null,
                    "INSERT INTO signed_prekeys(spk_id, device_id, public_key, signature, status, created_at_epoch_seconds) " +
                            "VALUES ('spk-second-active', '${local.id}', X'20', X'21', 'ACTIVE', 1)",
                    0,
                )
            }

            val store = DefaultIdentityStore(connection.database, DeviceType.DESKTOP)
            assertEquals(SignedPreKeyId("spk-current"), store.getActiveSignedPreKeyForDevice(local)?.id)
            assertEquals(SignedPreKeyId("spk-peer"), store.getActiveSignedPreKeyForDevice(peer)?.id)
            assertNull(store.getActiveSignedPreKeyForDevice(bare))
            assertNull(store.getSignedPreKey(SignedPreKeyId("spk-old")))
            val localKeys = store.getLocalSignedPreKeys()
            assertEquals(listOf(SignedPreKeyId("spk-current")), localKeys.map { it.preKey.id })
            assertEquals(SignedPreKeyStatus.ACTIVE, assertNotNull(localKeys.singleOrNull()).status)
        } finally {
            connection.driver.close()
        }
    }

    @Test
    fun versionEightStore_withTwoActiveRowsForOneDevice_keepsOnlyTheNewestOne() = runTest {
        val path = Files.createTempDirectory("yapyap-spk-migration").resolve("v.db").toString().replace('\\', '/')

        factory(path).createConnection().let { connection ->
            seedVersionEightStore(connection.driver)
            fun exec(sql: String) = connection.driver.execute(null, sql, 0)
            exec("INSERT INTO signed_prekeys VALUES ('spk-peer-newer', '${peer.id}', X'18', X'19', 1, 4000)")
            exec("INSERT INTO signed_prekeys VALUES ('spk-peer-oldest', '${peer.id}', X'1A', X'1B', 1, 100)")
            exec("INSERT INTO signed_prekeys VALUES ('spk-tie-a', '${bare.id}', X'1C', X'1D', 1, 5000)")
            exec("INSERT INTO signed_prekeys VALUES ('spk-tie-z', '${bare.id}', X'1E', X'1F', 1, 5000)")
            connection.driver.close()
        }

        val connection = factory(path).createConnection()
        try {
            val driver = connection.driver
            assertEquals(YapYapDatabase.Schema.version, readPragmaUserVersion(driver))
            assertEquals(
                listOf("spk-current", "spk-peer-newer", "spk-tie-z"),
                rows(driver, "SELECT spk_id FROM signed_prekeys WHERE status = 'ACTIVE' ORDER BY spk_id", columns = 1).map { it[0] },
            )
            assertEquals(
                3L,
                rows(driver, "SELECT COUNT(*) FROM signed_prekeys", columns = 1).single().single().toLong(),
            )
            assertEquals(emptyList(), rows(driver, "PRAGMA foreign_key_check", columns = 4), "foreign_key_check")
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
