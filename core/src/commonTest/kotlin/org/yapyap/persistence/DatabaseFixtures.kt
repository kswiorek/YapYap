package org.yapyap.persistence

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.StoredMessage
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.protocol.envelopes.MessageAttachment
import org.yapyap.protocol.identity.AccountIdentity
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.openTestMemoryDriver
import kotlin.uuid.Uuid

/** A fresh in-memory database with the migrated schema. */
internal fun openMemoryDatabase(): DatabaseConnection =
    DatabaseFactory(object : DriverFactory {
        override fun createDriver(): SqlDriver = openTestMemoryDriver()
    }).createConnection()

/**
 * Minimal account + local device rows satisfying FK from [dedup] → [devices].
 */
internal suspend fun seedLocalAccountAndDevice(
    database: YapYapDatabase,
    accountId: AccountId,
    deviceId: PeerId,
) {
    val repo = DefaultIdentityStore(database, DeviceType.DESKTOP)
    val accountRecord = AccountIdentity(
        accountId = accountId,
        displayName = "Fixture Account",
        signingKey = SigningPublicKey(byteArrayOf(0x0A, 0x0B, 0x0C)),
    )
    val deviceRecord = DeviceIdentity(
        deviceId = deviceId,
        signingKey = SigningPublicKey(byteArrayOf(0x01, 0x02)),
        encryptionKey = EncryptionPublicKey(byteArrayOf(0x03, 0x04)),
    )
    repo.insertLocalAccount(identity = accountRecord)
    repo.insertLocalDevice(accountId = accountId, identity = deviceRecord)
}

internal val FixtureAccountId = AccountId("fixture-account-id")
internal val FixtureDevicePeerId =
    PeerId("fixturedevicepeeridaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

internal val FixtureTorEndpoint = TorEndpoint(onionAddress = "fixturerelay.onion", port = 443)

internal val FixtureRemotePeerId =
    PeerId("fixtureremotepeeridbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")

/**
 * Insert a room row satisfying FK from [messages] → [rooms].
 */
internal fun seedRoom(
    database: YapYapDatabase,
    roomId: RoomId = RoomId(Uuid.random()),
    name: String = "Test Room",
    type: RoomType = RoomType.TEXT_CHANNEL,
) {
    database.roomQueries.insertRoom(roomId, null, type, name)
}

internal suspend fun seedPeerDevice(
    database: YapYapDatabase,
    accountId: AccountId,
    deviceId: PeerId,
    torEndpoint: TorEndpoint = TorEndpoint(onionAddress = "peer.onion", port = 80),
) {
    val repo = DefaultIdentityStore(database, DeviceType.DESKTOP)
    val deviceRecord = DeviceIdentity(
        deviceId = deviceId,
        signingKey = SigningPublicKey(byteArrayOf(0x05, 0x06)),
        encryptionKey = EncryptionPublicKey(byteArrayOf(0x07, 0x08)),
    )
    repo.insertPeerDevice(
        accountId = accountId,
        deviceType = DeviceType.DESKTOP,
        identity = deviceRecord,
        torEndpoint = torEndpoint,
    )
}

internal suspend fun seedLocalAndRemoteDevices(database: YapYapDatabase) {
    seedLocalAccountAndDevice(database, FixtureAccountId, FixtureDevicePeerId)
    seedPeerDevice(database, FixtureAccountId, FixtureRemotePeerId, FixtureTorEndpoint)
}

/** READ | WRITE | REACT: what an ACTIVE member holds under the standalone default settings. */
internal const val StandardAccessMask: Int = 1 or 2 or 4

/** The access mask holding exactly [bits]. */
internal fun maskOf(vararg bits: AccessBit): Int = bits.fold(0) { mask, bit -> mask or (1 shl bit.index) }

/**
 * Seeds the fold's access output for an existing `room_members` row: its effective bits (the fold
 * commit writes them; the render queries read them).
 */
internal fun seedAccess(db: YapYapDatabase, room: RoomId, account: AccountId, mask: Int = StandardAccessMask) {
    val row = db.roomQueries.selectMemberRow(room, account).executeAsOne()
    db.roomQueries.updateFoldMember(
        roomId = room,
        accountId = account,
        role = row.role,
        status = row.status,
        removalNodeId = row.removal_node_id,
        accessBits = mask.toLong(),
        extraBits = row.extra_bits,
        causeNodeId = row.cause_node_id,
    )
}

/**
 * The small world of the SQL tests: the app's stores on one database, a [room] that exists once it is used, members
 * with their access bits and boundaries, and message nodes hung from one another.
 *
 * The node builders only build; [store] writes a node the way ingest would. Each built node is one second newer than
 * the one before unless `at` says otherwise.
 */
internal class ChatWorld(
    private val roomId: RoomId = RoomId(Uuid.random()),
    private val stores: TestStores = TestStores(),
) : AutoCloseable {
    val database = stores.database
    val driver = stores.connection.driver
    val messages = stores.messages
    val rooms = stores.rooms
    val spaces = stores.spaces
    val causalHolds = stores.causalHolds
    val pendingSyncs = stores.pendingSyncs
    val readTips = stores.readTips
    val deliveries = stores.deliveries
    private var tick = 0L

    /** The account the world is seen from. */
    val me = FixtureAccountId

    val room: RoomId by lazy { addRoom(id = roomId) }

    override fun close() = stores.close()

    fun addRoom(type: RoomType = RoomType.TEXT_CHANNEL, id: RoomId = RoomId(Uuid.random())): RoomId {
        seedRoom(database, id, type = type)
        return id
    }

    /** The account row that a membership needs. */
    suspend fun account(id: AccountId): AccountId {
        stores.identity.upsertChainAccount(id, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, id.id)
        return id
    }

    suspend fun join(
        account: AccountId = me,
        room: RoomId = this.room,
        mask: Int = StandardAccessMask,
        status: RoomMemberStatus = RoomMemberStatus.ACTIVE,
        role: RoomMemberRole = RoomMemberRole.MEMBER,
        removalNode: MessageId? = null,
    ): AccountId {
        account(account)
        rooms.upsertMember(room, account, role, status, removalNode)
        grant(account, mask, room)
        return account
    }

    /** What a removal leaves behind: no bits, and every bit's boundary at the node [at]. */
    suspend fun remove(
        account: AccountId,
        at: MessageId,
        status: RoomMemberStatus = RoomMemberStatus.REMOVED,
        room: RoomId = this.room,
    ) {
        join(account, room, mask = 0, status = status, removalNode = at)
        for (bit in listOf(AccessBit.WRITE, AccessBit.REACT, AccessBit.PIN)) revoke(account, bit, at, room)
    }

    fun grant(account: AccountId, mask: Int = StandardAccessMask, room: RoomId = this.room) =
        seedAccess(database, room, account, mask)

    /** A boundary row for one non-READ [bit]: the node that revoked it. */
    fun revoke(account: AccountId, bit: AccessBit, at: MessageId, room: RoomId = this.room) {
        database.roomQueries.insertBoundary(room, account, bit.index.toLong(), at)
    }

    /** The re-grant: the fold commit replaces the room's boundaries. */
    fun clearBoundaries(room: RoomId = this.room) {
        database.roomQueries.deleteBoundariesOfRoom(room)
    }

    /** The room's stored non-READ boundaries: the node that revoked each (account, bit). */
    fun boundaries(room: RoomId = this.room): Map<Pair<AccountId, AccessBit>, MessageId> =
        driver.executeQuery(
            identifier = null,
            sql = "SELECT account_id, bit, boundary_node_id FROM room_access_boundaries WHERE room_id = ?",
            mapper = { cursor ->
                val rows = mutableMapOf<Pair<AccountId, AccessBit>, MessageId>()
                while (cursor.next().value) {
                    val bit = cursor.getLong(1)?.toInt()
                    rows[AccountId(cursor.getString(0).orEmpty()) to AccessBit.entries.single { it.index == bit }] =
                        MessageIdAdapter.decode(cursor.getString(2).orEmpty())
                }
                QueryResult.Value(rows)
            },
            parameters = 1,
            binders = { bindString(0, RoomIdAdapter().encode(room)) },
        ).value

    fun text(
        sender: AccountId = me,
        parents: List<MessageId> = emptyList(),
        room: RoomId = this.room,
        at: Long = ++tick,
        body: String = "m$at",
        id: MessageId = MessageId(Uuid.random()),
        replyTo: MessageId? = null,
        threadRoot: MessageId? = null,
        threadName: String? = null,
        attachments: List<MessageAttachment> = emptyList(),
    ) = DagPayload.Text(
        messageId = id,
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        text = body,
        replyTo = replyTo,
        threadRoot = threadRoot,
        threadName = threadName,
        attachments = attachments,
        authorSignature = byteArrayOf(1),
    )

    fun call(sender: AccountId = me, parents: List<MessageId> = emptyList(), at: Long = ++tick) = DagPayload.Call(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        change = CallChange.JOINED,
        boundary = true,
        authorSignature = byteArrayOf(1),
    )

    fun reaction(
        target: MessageId,
        sender: AccountId = me,
        parents: List<MessageId> = emptyList(),
        key: String = "up",
        op: MarkOp = MarkOp.ADD,
        at: Long = ++tick,
        id: MessageId = MessageId(Uuid.random()),
    ) = DagPayload.Reaction(
        messageId = id,
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        target = target,
        key = key,
        op = op,
    )

    fun pin(
        target: MessageId,
        sender: AccountId = me,
        parents: List<MessageId> = emptyList(),
        op: MarkOp = MarkOp.ADD,
        at: Long = ++tick,
        id: MessageId = MessageId(Uuid.random()),
    ) = DagPayload.Pin(
        messageId = id,
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        target = target,
        op = op,
    )

    fun roomEvent(
        sender: AccountId = me,
        parents: List<MessageId> = emptyList(),
        room: RoomId = this.room,
        eventBytes: ByteArray = byteArrayOf(0),
        at: Long = ++tick,
    ) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(at),
        eventBytes = eventBytes,
        authorSignature = byteArrayOf(1),
    )

    suspend fun <T : DagPayload> store(
        node: T,
        state: VerificationState = VerificationState.VERIFIED,
        orphaned: Boolean = false,
        complete: Boolean = !orphaned,
    ): T {
        messages.insert(node, isOrphaned = orphaned, ancestryComplete = complete, verificationState = state)
        return node
    }

    suspend fun store(vararg nodes: DagPayload) {
        for (node in nodes) store(node, VerificationState.VERIFIED)
    }

    fun execute(sql: String) {
        driver.execute(identifier = null, sql = sql, parameters = 0)
    }

    /** The first column of the first row. */
    fun number(sql: String): Long = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L) },
        parameters = 0,
    ).value

    /** Every row of a query of [columns] columns, as text. */
    fun rows(sql: String, columns: Int): List<String> = driver.executeQuery(
        identifier = null,
        sql = sql,
        mapper = { cursor ->
            val rows = mutableListOf<String>()
            while (cursor.next().value) rows += (0 until columns).joinToString("|") { cursor.getString(it).orEmpty() }
            QueryResult.Value(rows)
        },
        parameters = 0,
    ).value
}

internal fun idsOf(rows: List<StoredMessage>): List<MessageId> = rows.map { it.payload.messageId }

/** A migration to version 2 that leaves a row whose parent is missing. */
internal object ViolatingMigration : SqlSchema<QueryResult.Value<Unit>> {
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

internal fun readPragmaUserVersion(driver: SqlDriver): Long =
    driver.executeQuery(
        identifier = null,
        sql = "PRAGMA user_version",
        mapper = { cursor ->
            if (!cursor.next().value) {
                QueryResult.Value(0L)
            } else {
                QueryResult.Value(cursor.getLong(0) ?: 0L)
            }
        },
        parameters = 0,
        binders = null,
    ).value

internal fun readPragmaForeignKeys(driver: SqlDriver): Boolean =
    driver.executeQuery(
        identifier = null,
        sql = "PRAGMA foreign_keys",
        mapper = { cursor ->
            if (!cursor.next().value) {
                QueryResult.Value(false)
            } else {
                QueryResult.Value((cursor.getLong(0) ?: 0L) != 0L)
            }
        },
        parameters = 0,
        binders = null,
    ).value
