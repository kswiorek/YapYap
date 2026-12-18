package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DirectStanding
import org.yapyap.orchestrator.store.PairRelation
import org.yapyap.orchestrator.store.RelationState
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/**
 * SQL contract for the room fold's storage boundary (docs/room events.md §4–§5):
 * the foldable filter is exactly `VERIFIED` ∧ stored flag, the chat-room sweep
 * excludes GLOBAL, the fold commit's room row is a targeted update, and the member-table
 * FKs are enforced — which is what makes projection deferral load-bearing.
 */
class RoomFoldQueriesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun textIn(roomId: RoomId, tick: Long): DagPayload.Text =
        DagPayload.Text(
            messageId = MessageId(Uuid.random()),
            roomId = roomId,
            senderAccountId = FixtureAccountId,
            authorDeviceId = FixtureDevicePeerId,
            prevIds = emptyList(),
            createdAt = epochSeconds(tick),
            text = "hi",
        )

    @Test
    fun findFoldableInRoom_returns_verified_complete_only() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val messages = DefaultMessageRepository(db)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "foldable")

        val good = textIn(room, 1L)
        messages.insert(
            good,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )
        val incomplete = textIn(room, 2L)
        messages.insert(
            incomplete,
            isOrphaned = false,
            ancestryComplete = false,
            verificationState = VerificationState.VERIFIED
        )
        val pending = textIn(room, 3L)
        messages.insert(
            pending,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.PENDING
        )
        val rejected = textIn(room, 4L)
        messages.insert(
            rejected,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.REJECTED
        )
        val otherRoom = textIn(RoomId(Uuid.random()), 5L)
        // Note: otherRoom's room row must exist for the messages FK.
        rooms.ensureRoomExists(otherRoom.roomId, RoomType.TEXT_CHANNEL, "other")
        messages.insert(
            otherRoom,
            isOrphaned = false,
            ancestryComplete = true,
            verificationState = VerificationState.VERIFIED
        )

        val foldable = messages.findFoldableInRoom(room)
        assertEquals(listOf(good.messageId), foldable.map { it.payload.messageId })
    }

    @Test
    fun allChatRoomIds_excludes_global() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        rooms.ensureRoomExists(RoomId.GLOBAL, RoomType.GLOBAL_CONTROL, "global")
        val chatA = RoomId(Uuid.random())
        val chatB = RoomId(Uuid.random())
        rooms.ensureRoomExists(chatA, RoomType.TEXT_CHANNEL, "a")
        rooms.ensureRoomExists(chatB, RoomType.TEXT_CHANNEL, "b")

        assertEquals(setOf(chatA, chatB), rooms.allChatRoomIds().toSet())
    }

    @Test
    fun commitFold_overwrites_provisional_row() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.UNKNOWN, "")

        rooms.commitFoldNow(
            room,
            "real name",
            RoomType.TEXT_CHANNEL,
            null,
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap(),
            null,
        )

        val row = db.roomQueries.selectRoomById(room).executeAsOne()
        assertEquals("real name", row.name)
        assertEquals(RoomType.TEXT_CHANNEL, row.type)
        assertNull(row.space_id)
        // A second commit is idempotent.
        rooms.commitFoldNow(
            room,
            "real name",
            RoomType.TEXT_CHANNEL,
            null,
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap(),
            null,
        )
        assertEquals("real name", db.roomQueries.selectRoomById(room).executeAsOne().name)
    }

    @Test
    fun commitFoldNow_directRelation_replacedThenRemoved() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val local = AccountId("relation-local")
        val requester = AccountId("relation-requester")
        val first = MessageId(Uuid.random())
        val second = MessageId(Uuid.random())
        val identities = DefaultIdentityStore(db, DeviceType.DESKTOP)
        for (account in listOf(local, requester)) {
            identities.upsertChainAccount(account, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, account.id)
        }
        val members = listOf(local, requester).map {
            RoomMember(it, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, accessBits = AccessBit.GRANTABLE)
        }
        fun commit(relation: PairRelation?) = rooms.commitFoldNow(
            room, "", RoomType.DIRECT, null, RoomSettings.STANDALONE, members, emptyMap(), relation,
        )

        commit(PairRelation(RelationState.REQUESTED, requester, epochSeconds(5), null, first))
        val rejected = PairRelation(RelationState.REJECTED, requester, null, epochSeconds(9), second)
        commit(rejected)
        assertEquals(listOf(DirectStanding(room, requester, false, rejected)), rooms.directStandings(local))

        commit(null)
        assertEquals(listOf(DirectStanding(room, requester, false, PairRelation.NONE)), rooms.directStandings(local))
    }

    @Test
    fun commitFold_keeps_unknown_space_claim_without_throwing() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        val claim = SpaceId(RoomId(Uuid.random()))
        rooms.ensureRoomExists(room, RoomType.UNKNOWN, "")

        // The claim has no FK: it is checked at read by the link rule, so an unknown space commits.
        rooms.commitFoldNow(
            room,
            "spaced",
            RoomType.TEXT_CHANNEL,
            claim,
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap(),
            null,
        )

        val row = db.roomQueries.selectRoomById(room).executeAsOne()
        assertEquals("spaced", row.name)
        assertEquals(claim, row.space_id)
    }

    @Test
    fun member_insert_for_unknown_account_fails_fk() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "fk")

        // Negative test (d3): the account_id FK is enforced, so the projector must
        // defer rows for accounts not yet in `accounts` — inserting blind would crash.
        val failure = assertFailsWith<Exception> {
            rooms.upsertMember(room, AccountId("never-synced"), RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        }
        assertTrue(
            failure.message?.contains("FOREIGN", ignoreCase = true) == true,
            "expected an FK violation, got: ${failure.message}",
        )
        assertNull(
            db.roomQueries.selectAllMembersForRoom(room).executeAsList()
                .firstOrNull { it.account_id == AccountId("never-synced") },
        )
    }

    @Test
    fun membersOfRoom_returns_active_only() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "active-only")
        val removed = AccountId("removed-account")
        DefaultIdentityStore(db, DeviceType.DESKTOP).upsertChainAccount(
            removed, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "removed",
        )
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(room, removed, RoomMemberRole.ADMIN, RoomMemberStatus.REMOVED)

        // Access read: REMOVED rows never grant access (docs/room events.md §5).
        assertEquals(listOf(FixtureAccountId), rooms.membersOfRoom(room))
    }

    @Test
    fun memberStatusesOfRoom_returns_all_rows_with_status() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        val rooms = DefaultRoomRepository(db)
        val room = RoomId(Uuid.random())
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "statuses")
        val removed = AccountId("removed-account")
        DefaultIdentityStore(db, DeviceType.DESKTOP).upsertChainAccount(
            removed, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, "removed",
        )
        rooms.upsertMember(room, FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE)
        rooms.upsertMember(room, removed, RoomMemberRole.ADMIN, RoomMemberStatus.REMOVED)

        // GUI read: every committed row, with the status the GUI reads for the
        // member list and removal banner (docs/room events.md §3) — including REMOVED rows.
        val rows = rooms.memberStatusesOfRoom(room).associateBy { it.accountId }
        assertEquals(
            RoomMember(FixtureAccountId, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            rows[FixtureAccountId],
        )
        assertEquals(
            RoomMember(removed, RoomMemberRole.ADMIN, RoomMemberStatus.REMOVED),
            rows[removed],
        )
    }
}
