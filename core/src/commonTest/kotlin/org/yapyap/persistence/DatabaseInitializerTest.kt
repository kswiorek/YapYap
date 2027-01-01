package org.yapyap.persistence

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import org.yapyap.testfixtures.openTestMemoryDriver
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The store's version path (guide §4): a new store is created at the current version, and an older
 * one runs the `.sqm` migrations up to it, foreign keys back on afterwards.
 */
class DatabaseInitializerTest {

    private val driver: SqlDriver = openTestMemoryDriver()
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
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        revertDeviceServices()
        revertRelationSchema()
        revertSpaceSchema()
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
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        revertDeviceServices()
        revertRelationSchema()
        revertSpaceSchema()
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
    fun initialize_storeBeforeSpaces_rebuildsRoomsAndAddsSpaceSchema() {
        createVersion3RoomTables()
        exec(
            "CREATE TABLE outbox (packet_id TEXT NOT NULL PRIMARY KEY, target_device_id TEXT NOT NULL, " +
                    "retry_count INTEGER NOT NULL, next_retry_at INTEGER NOT NULL, tag_kind INTEGER, tag_id TEXT, " +
                    "retry_class INTEGER NOT NULL)",
        )
        exec("CREATE TABLE dedup (packet_id TEXT NOT NULL PRIMARY KEY)")
        exec(
            "CREATE TABLE messages (message_id TEXT NOT NULL PRIMARY KEY, room_id TEXT NOT NULL, " +
                    "verification_state TEXT NOT NULL, is_orphaned INTEGER NOT NULL, ancestry_complete INTEGER NOT NULL)",
        )
        exec("CREATE TABLE message_parents (message_id TEXT NOT NULL, parent_id TEXT NOT NULL)")
        exec("INSERT INTO accounts (account_id) VALUES ('alice'), ('bob'), ('carol')")
        exec("INSERT INTO rooms (room_id, space_id, type, name) VALUES ('aa', NULL, 'TEXT_CHANNEL', 'general')")
        exec(
            "INSERT INTO room_members (room_id, account_id, role, status, removal_node_id, joined_timestamp) VALUES " +
                    "('aa', 'alice', 'OWNER', 'ACTIVE', NULL, 7), ('aa', 'bob', 'MEMBER', 'ACTIVE', NULL, 8), " +
                    "('aa', 'carol', 'MEMBER', 'REMOVED', 'ff', 9)",
        )
        exec("PRAGMA user_version = 4")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, longPragma("foreign_keys"))
        assertEquals(0L, count("SELECT count(*) FROM pragma_foreign_key_check"))
        assertFalse(tableExists("spaces"))
        for (table in listOf(
            "room_access_boundaries", "space_rooms", "space_room_access", "space_former_owners", "space_offers",
            "space_roles", "role_assignments",
        )) {
            assertTrue(tableExists(table), table)
        }
        assertEquals(1L, count("SELECT count(*) FROM rooms WHERE room_id = 'aa' AND name = 'general'"))
        assertEquals(
            1L,
            count(
                "SELECT count(*) FROM rooms WHERE room_id = 'aa' AND space_id IS NULL AND default_bits = 6 " +
                        "AND join_policy = 'CLOSED' AND archived = 0 AND settings_cause_node_id IS NULL",
            ),
        )
        assertEquals(1L, count("SELECT count(*) FROM pragma_index_list('rooms') WHERE name = 'rooms_space_idx'"))
        assertEquals(15L, count("SELECT access_bits FROM room_members WHERE account_id = 'alice'"))
        assertEquals(7L, count("SELECT access_bits FROM room_members WHERE account_id = 'bob'"))
        assertEquals(0L, count("SELECT access_bits FROM room_members WHERE account_id = 'carol'"))
        assertEquals(3L, count("SELECT count(*) FROM room_members WHERE cause_node_id IS NULL AND extra_bits = 0"))
        assertEquals(7L, count("SELECT joined_timestamp FROM room_members WHERE account_id = 'alice'"))
    }

    @Test
    fun initialize_storeBeforeScopedMetadata_keepsRowsAndAllowsOneSubjectPerScope() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        revertDeviceServices()
        revertRelationSchema()
        revertScopedMetadata()
        exec("INSERT INTO metadata_entries VALUES ('ROOM', 'r1', 'c1', 'name', 'one')")
        exec("INSERT INTO media_refs VALUES ('ROOM', 'r1', 'c1', 'avatar', 'f1', 'image/png', 10, NULL, NULL)")
        exec("PRAGMA user_version = 6")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, longPragma("foreign_keys"))
        assertEquals(
            1L,
            count("SELECT count(*) FROM metadata_entries WHERE scope_room_id = 'c1' AND entry_value = 'one'")
        )
        assertEquals(1L, count("SELECT count(*) FROM media_refs WHERE scope_room_id = 'c1' AND file_id = 'f1'"))
        exec("INSERT INTO metadata_entries VALUES ('ROOM', 'r1', 'c2', 'name', 'two')")
        exec("INSERT INTO media_refs VALUES ('ROOM', 'r1', 'c2', 'avatar', 'f2', 'image/png', 10, NULL, NULL)")
        assertEquals(
            1L,
            count("SELECT count(*) FROM pragma_index_list('media_refs') WHERE name = 'media_refs_file_idx'")
        )
    }

    @Test
    fun initialize_storeBeforeRelations_addsRelationTable() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        revertDeviceServices()
        revertRelationSchema()
        exec("INSERT INTO rooms (room_id, type, name) VALUES ('dm', 'DIRECT', '')")
        exec("PRAGMA user_version = 7")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, longPragma("foreign_keys"))
        assertTrue(tableExists("room_relations"))
        exec("INSERT INTO room_relations (room_id, state) VALUES ('dm', 'NONE')")
        assertEquals(0L, count("SELECT count(*) FROM pragma_foreign_key_check"))
    }

    @Test
    fun initialize_storeBeforeDeviceServices_addsServicesAndPushTargets() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        revertDeviceServices()
        insertDevice()
        exec("PRAGMA user_version = 8")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, longPragma("foreign_keys"))
        exec("INSERT INTO device_services (device_id, service_kind, body) VALUES ('d', 1, x'00')")
        assertFailsWith<Exception> {
            exec("INSERT INTO device_services (device_id, service_kind, body) VALUES ('missing', 1, x'00')")
        }
        assertTrue(tableExists("device_push_targets"))
    }

    @Test
    fun initialize_storeBeforePushTargets_addsTheTableAndKeepsTheServices() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        revertPushTargets()
        insertDevice()
        exec("INSERT INTO device_services (device_id, service_kind, body) VALUES ('d', 1, x'00')")
        exec("PRAGMA user_version = 9")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, longPragma("foreign_keys"))
        assertEquals(1L, count("SELECT count(*) FROM device_services"))
        assertEquals(0L, count("SELECT count(push_wake) FROM outbox"))
        exec("INSERT INTO device_push_targets (device_id, target_kind, token_or_endpoint) VALUES ('d', 1, 'token')")
        assertEquals(0L, count("SELECT count(*) FROM pragma_foreign_key_check"))
    }

    @Test
    fun initialize_storeBeforeReadTips_countsEverythingHeldAsRead() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        revertReadTips()
        exec("INSERT INTO rooms (room_id, type, name) VALUES ('r', 'TEXT_CHANNEL', 'R')")
        for ((id, room, parents) in listOf(
            Triple("first", "r", emptyList()),
            Triple("left", "r", listOf("first")),
            Triple("right", "r", listOf("first")),
            Triple("orphan", "r", listOf("missing")),
            Triple("global", GLOBAL_ROOM, emptyList<String>()),
        )) {
            exec(
                "INSERT INTO messages (message_id, room_id, sender_account_id, author_device_id, verification_state, " +
                        "created_at_epoch_seconds, payload_type, message_payload, is_orphaned, ancestry_complete) " +
                        "VALUES ('$id', '$room', 'a', 'd', 'VERIFIED', 1, 'TEXT', x'00', ${if (id == "orphan") "1, 0" else "0, 1"})",
            )
            parents.forEach { exec("INSERT INTO message_parents (message_id, parent_id) VALUES ('$id', '$it')") }
        }
        exec("PRAGMA user_version = 10")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, count("SELECT count(*) FROM read_positions WHERE room_id = 'r' AND baseline_known = 1"))
        assertEquals(1L, count("SELECT count(*) FROM read_positions"))
        assertEquals(4L, count("SELECT count(*) FROM read_tips WHERE room_id = 'r'"))
        assertEquals(2L, count("SELECT count(*) FROM read_tips WHERE message_id IN ('left', 'right') AND kind = 'TIP'"))
        // What the orphan is missing arrives after the upgrade: that was not read.
        assertEquals(1L, count("SELECT count(*) FROM read_tips WHERE message_id = 'orphan' AND kind = 'PARTIAL'"))
        assertEquals(1L, count("SELECT count(*) FROM read_tips WHERE message_id = 'missing' AND kind = 'HOLE'"))
    }

    @Test
    fun initialize_storeBeforeOpenedContent_keepsThePacketsHandled() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertOpenedContent()
        exec("INSERT INTO dedup (packet_id, source_device_id, received_at) VALUES ('p', 'd', 1)")
        exec("PRAGMA user_version = 11")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, count("SELECT count(*) FROM dedup WHERE packet_id = 'p' AND content_id IS NULL"))
        assertEquals(1L, count("SELECT count(*) FROM pragma_index_list('dedup') WHERE name = 'dedup_content_idx'"))
    }

    @Test
    fun initialize_storeBeforeDueIndex_addsIt() {
        initializer.initialize(driver)
        revertAccountSettings()
        revertDueIndex()
        exec("PRAGMA user_version = 12")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertEquals(1L, count("SELECT count(*) FROM pragma_index_list('outbox') WHERE name = 'outbox_due_idx'"))
    }

    @Test
    fun initialize_storeBeforeAccountSettings_addsTheTable() {
        initializer.initialize(driver)
        revertAccountSettings()
        exec("PRAGMA user_version = 13")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertTrue(tableExists("account_settings"))
    }

    @Test
    fun initialize_storeBeforeNetworkGenesis_addsTheTable() {
        initializer.initialize(driver)
        revertNetworkGenesis()
        exec("PRAGMA user_version = 14")

        assertFalse(initializer.initialize(driver))

        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
        assertTrue(tableExists("network_genesis"))
    }

    @Test
    fun initialize_migrationLeavesForeignKeyViolation_rollsItBack() {
        exec("PRAGMA user_version = 1")

        assertFailsWith<IllegalStateException> { DatabaseInitializer(ViolatingMigration).initialize(driver) }

        assertEquals(1L, longPragma("user_version"))
        assertFalse(tableExists("child"))
        assertEquals(1L, longPragma("foreign_keys"))
    }

    @Test
    fun initialize_currentStore_leavesItAsIs() {
        initializer.initialize(driver)
        assertFalse(initializer.initialize(driver))
        assertEquals(YapYapDatabase.Schema.version, longPragma("user_version"))
    }

    private fun insertDevice() {
        exec(
            "INSERT INTO accounts (account_id, is_local_account, role, status, display_name) " +
                    "VALUES ('a', 0, 'MEMBER', 'ACTIVE', 'A')",
        )
        exec(
            "INSERT INTO devices (device_id, is_local_device, account_id, device_type, onion_address, onion_port, " +
                    "signing_pub_key, encryption_pub_key, status) " +
                    "VALUES ('d', 0, 'a', 'DESKTOP', 'd.onion', 80, x'01', x'02', 'ACTIVE')",
        )
    }

    /** Undoes migration 14 on a current store: the pinned genesis goes. */
    private fun revertNetworkGenesis() {
        exec("DROP TABLE network_genesis")
    }

    /** Undoes migrations 13 and 14 on a current store: the account's settings go. */
    private fun revertAccountSettings() {
        revertNetworkGenesis()
        exec("DROP TABLE account_settings")
    }

    /** Undoes migration 12 on a current store: the index of the outbox's due pass goes. */
    private fun revertDueIndex() {
        exec("DROP INDEX outbox_due_idx")
    }

    /** Undoes migrations 11 and 12 on a current store: the packets' content ids go. */
    private fun revertOpenedContent() {
        revertDueIndex()
        exec("DROP INDEX dedup_content_idx")
        exec("ALTER TABLE dedup DROP COLUMN content_id")
    }

    /** Undoes migration 10 on a current store: the read tips go. */
    private fun revertReadTips() {
        exec("DROP TABLE read_tips")
        exec("DROP TABLE read_positions")
    }

    /** Undoes migration 9 on a current store: the push target table and the outbox's wake mark go. */
    private fun revertPushTargets() {
        exec("DROP TABLE device_push_targets")
        exec("ALTER TABLE outbox DROP COLUMN push_wake")
    }

    /** Undoes migration 8 on a current store: the device services table goes. */
    private fun revertDeviceServices() {
        exec("DROP TABLE device_services")
    }

    /** Undoes migration 7 on a current store: the DM relation table goes. */
    private fun revertRelationSchema() {
        exec("DROP TABLE room_relations")
    }

    /** Undoes migrations 4 and 5 on a current store: the space tables go, the legacy `spaces` table comes back. */
    private fun revertSpaceSchema() {
        for (table in listOf(
            "room_access_boundaries", "space_rooms", "space_room_access", "space_former_owners", "space_offers",
            "space_roles", "role_assignments",
        )) {
            exec("DROP TABLE $table")
        }
        for (column in listOf("access_bits", "extra_bits", "cause_node_id")) {
            exec("ALTER TABLE room_members DROP COLUMN $column")
        }
        exec("CREATE TABLE spaces (space_id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, avatar_url TEXT)")
    }

    /** Undoes migration 6 on a current store: both metadata tables go back to the pre-scope primary key. */
    private fun revertScopedMetadata() {
        exec("DROP TABLE metadata_entries")
        exec("DROP TABLE media_refs")
        createUnscopedMetadataTables()
    }

    /** The metadata tables as migration 2 created them, before migration 6 put the scope into the key. */
    private fun createUnscopedMetadataTables() {
        exec(
            "CREATE TABLE metadata_entries (subject_kind TEXT NOT NULL, subject_id TEXT NOT NULL, " +
                    "scope_room_id TEXT NOT NULL, entry_key TEXT NOT NULL, entry_value TEXT NOT NULL, " +
                    "PRIMARY KEY (subject_kind, subject_id, entry_key))",
        )
        exec(
            "CREATE TABLE media_refs (subject_kind TEXT NOT NULL, subject_id TEXT NOT NULL, " +
                    "scope_room_id TEXT NOT NULL, media_key TEXT NOT NULL, file_id TEXT NOT NULL, " +
                    "mime_type TEXT NOT NULL, total_bytes INTEGER NOT NULL, pixel_width INTEGER, " +
                    "pixel_height INTEGER, PRIMARY KEY (subject_kind, subject_id, media_key))",
        )
        exec("CREATE INDEX media_refs_file_idx ON media_refs(file_id)")
    }

    private fun dropMarkSchema() {
        exec("DROP TABLE message_reactions")
        exec("DROP INDEX messages_room_mark_idx")
        for (column in listOf("mark_target", "mark_key", "authorization")) {
            exec("ALTER TABLE messages DROP COLUMN $column")
        }
    }

    /** The pre-spaces shape of the tables migration 4 rebuilds, with the foreign keys it must not leave dangling. */
    private fun createVersion3RoomTables() {
        createUnscopedMetadataTables()
        exec("CREATE TABLE accounts (account_id TEXT NOT NULL PRIMARY KEY)")
        exec("CREATE TABLE spaces (space_id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, avatar_url TEXT)")
        exec(
            "CREATE TABLE rooms (room_id TEXT NOT NULL PRIMARY KEY, space_id TEXT, type TEXT NOT NULL, " +
                    "name TEXT NOT NULL, FOREIGN KEY (space_id) REFERENCES spaces(space_id))",
        )
        exec("CREATE INDEX rooms_space_idx ON rooms(space_id)")
        exec(
            "CREATE TABLE room_members (room_id TEXT NOT NULL, account_id TEXT NOT NULL, role TEXT NOT NULL, " +
                    "status TEXT NOT NULL, removal_node_id TEXT, joined_timestamp INTEGER NOT NULL, " +
                    "PRIMARY KEY (room_id, account_id), FOREIGN KEY (room_id) REFERENCES rooms(room_id), " +
                    "FOREIGN KEY (account_id) REFERENCES accounts(account_id))",
        )
    }

    private fun count(sql: String): Long = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
        binders = null,
    ).value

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

    private companion object {
        const val GLOBAL_ROOM = "00000000000000000000000000000000"
    }
}
