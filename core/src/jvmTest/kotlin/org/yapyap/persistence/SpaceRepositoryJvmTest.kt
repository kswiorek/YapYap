package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DefaultSpaceRepository
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.orchestrator.store.StoredSpaceOffer
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.JoinPolicy
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoleId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** SQL contract of the space columns and tables (docs/spaces/plan-C.md C1.2): the fold commit, the catalog and the offer inbox. */
class SpaceRepositoryJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private fun newRoom() = RoomId(Uuid.random())
    private fun newSpace() = SpaceId(newRoom())
    private fun newNode() = MessageId(Uuid.random())

    private suspend fun seedAccount(db: YapYapDatabase, id: String): AccountId {
        val account = AccountId(id)
        DefaultIdentityStore(db, DeviceType.DESKTOP)
            .upsertChainAccount(account, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, id)
        return account
    }

    private val customSettings = RoomSettings(
        defaultBits = setOf(AccessBit.WRITE, AccessBit.PIN),
        joinPolicy = JoinPolicy.OPEN,
        archived = true,
        cause = MessageId(Uuid.parse("00000000-0000-0000-0000-00000000000a")),
    )

    @Test
    fun commitFold_newRoom_writesSettingsMembersAndBoundaries() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val alice = seedAccount(db, "alice")
        val bob = seedAccount(db, "bob")
        val room = newRoom()
        val space = newSpace()
        val removal = newNode()
        val cause = newNode()
        val boundary = newNode()

        rooms.commitFoldNow(
            room, "general", RoomType.TEXT_CHANNEL, space, customSettings,
            members = listOf(
                RoomMember(
                    alice,
                    RoomMemberRole.OWNER,
                    RoomMemberStatus.ACTIVE,
                    null,
                    setOf(AccessBit.READ, AccessBit.WRITE),
                    cause,
                    setOf(AccessBit.WRITE)
                ),
                RoomMember(bob, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, removal),
            ),
            boundaries = mapOf((bob to AccessBit.WRITE) to boundary),
        )

        val stored = rooms.roomOf(room)!!
        assertEquals(space, stored.spaceId)
        assertEquals("general", stored.name)
        assertEquals(customSettings, stored.settings)
        val byAccount = rooms.memberStatusesOfRoom(room).associateBy { it.accountId }
        assertEquals(setOf(AccessBit.READ, AccessBit.WRITE), byAccount.getValue(alice).accessBits)
        assertEquals(cause, byAccount.getValue(alice).causeNodeId)
        assertEquals(setOf(AccessBit.WRITE), byAccount.getValue(alice).extraBits)
        assertEquals(emptySet(), byAccount.getValue(bob).extraBits)
        assertEquals(removal, byAccount.getValue(bob).removalNodeId)
        assertEquals(emptySet(), byAccount.getValue(bob).accessBits)
        assertEquals(mapOf((bob to AccessBit.WRITE) to boundary), rooms.boundariesOf(room))
        assertEquals(alice, rooms.membersOfRoom(room).single())
    }

    @Test
    fun commitFold_secondCommit_replacesMembersBoundariesAndSettings() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val alice = seedAccount(db, "alice")
        val bob = seedAccount(db, "bob")
        val room = newRoom()
        rooms.commitFoldNow(
            room, "r", RoomType.TEXT_CHANNEL, null, customSettings,
            members = listOf(
                RoomMember(alice, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE),
                RoomMember(bob, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE),
            ),
            boundaries = mapOf((bob to AccessBit.REACT) to newNode(), (alice to AccessBit.PIN) to newNode()),
        )
        val keptBoundary = newNode()

        rooms.commitFoldNow(
            room, "renamed", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE,
            members = listOf(
                RoomMember(
                    alice,
                    RoomMemberRole.ADMIN,
                    RoomMemberStatus.ACTIVE,
                    null,
                    setOf(AccessBit.READ)
                )
            ),
            boundaries = mapOf((alice to AccessBit.PIN) to keptBoundary),
        )

        assertEquals("renamed", rooms.roomOf(room)!!.name)
        assertEquals(RoomSettings.STANDALONE, rooms.roomOf(room)!!.settings)
        val members = rooms.memberStatusesOfRoom(room)
        assertEquals(listOf(alice), members.map { it.accountId })
        assertEquals(RoomMemberRole.ADMIN, members.single().role)
        assertEquals(mapOf((alice to AccessBit.PIN) to keptBoundary), rooms.boundariesOf(room))
    }

    @Test
    fun commitFold_existingMember_keepsJoinedTimestamp() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val alice = seedAccount(db, "alice")
        val room = newRoom()
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "r")
        db.roomQueries.insertRoomMember(
            room,
            alice,
            RoomMemberRole.MEMBER,
            RoomMemberStatus.ACTIVE,
            null,
            epochSeconds(5)
        )

        rooms.commitFoldNow(
            room, "r", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE,
            members = listOf(RoomMember(alice, RoomMemberRole.ADMIN, RoomMemberStatus.ACTIVE)),
            boundaries = emptyMap(),
        )

        val raw = connection!!.driver.executeQuery(
            null, "SELECT joined_timestamp FROM room_members",
            { c ->
                app.cash.sqldelight.db.QueryResult.Value(if (c.next().value) c.getLong(0) else null)
            },
            0, null,
        ).value
        assertEquals(5L, raw)
        assertEquals(RoomMemberRole.ADMIN, rooms.memberRowOf(room, alice)!!.role)
    }

    @Test
    fun commitFold_emptyMembers_clearsMemberRows() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val alice = seedAccount(db, "alice")
        val room = newRoom()
        rooms.commitFoldNow(
            room, "r", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE,
            listOf(RoomMember(alice, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)), emptyMap(),
        )

        rooms.commitFoldNow(room, "r", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE, emptyList(), emptyMap())

        assertTrue(rooms.memberStatusesOfRoom(room).isEmpty())
    }

    @Test
    fun commitFold_readBoundary_isRejected() = runTest {
        connection = openMemoryDatabase()
        val db = connection!!.database
        val rooms = DefaultRoomRepository(db)
        val alice = seedAccount(db, "alice")
        val failed = runCatching {
            rooms.commitFoldNow(
                newRoom(), "r", RoomType.TEXT_CHANNEL, null, RoomSettings.STANDALONE, emptyList(),
                mapOf((alice to AccessBit.READ) to newNode()),
            )
        }
        assertTrue(failed.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun roomsOfSpace_roomsClaimingSpace_returnsOnlyThose() = runTest {
        connection = openMemoryDatabase()
        val rooms = DefaultRoomRepository(connection!!.database)
        val space = newSpace()
        val inSpace = newRoom()
        val elsewhere = newRoom()
        rooms.commitFoldNow(
            inSpace,
            "a",
            RoomType.TEXT_CHANNEL,
            space,
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap()
        )
        rooms.commitFoldNow(
            elsewhere,
            "b",
            RoomType.TEXT_CHANNEL,
            newSpace(),
            RoomSettings.STANDALONE,
            emptyList(),
            emptyMap()
        )

        assertEquals(listOf(inSpace), rooms.roomsOfSpace(space).map { it.roomId })
    }

    @Test
    fun allChatRoomIds_spaceControlRoom_isIncluded() = runTest {
        connection = openMemoryDatabase()
        val rooms = DefaultRoomRepository(connection!!.database)
        val control = newRoom()
        rooms.ensureRoomExists(control, RoomType.SPACE_CONTROL, "space")

        assertTrue(control in rooms.allChatRoomIds())
    }

    @Test
    fun replaceCatalog_secondReplace_swapsLinksAccessFormerOwnersRolesAndAssignments() = runTest {
        connection = openMemoryDatabase()
        val spaces = DefaultSpaceRepository(connection!!.database)
        val space = newSpace()
        val other = newSpace()
        val roomA = newRoom()
        val roomB = newRoom()
        val role = RoleId(Uuid.random())
        val staff = RoleId(Uuid.random())
        val mods = RoleId(Uuid.random())
        val first = SpaceCatalog(
            links = mapOf(roomA to RoomType.TEXT_CHANNEL, roomB to RoomType.VOICE_CHANNEL),
            access = mapOf(
                (roomA to role) to setOf(AccessBit.READ, AccessBit.WRITE),
                (roomB to role) to setOf(AccessBit.READ)
            ),
            archivedRooms = setOf(roomB),
            formerOwners = setOf(AccountId("old-owner")),
            roles = listOf(staff, mods),
            assignments = mapOf(
                AccountId("alice") to setOf(staff, mods),
                AccountId("bob") to setOf(mods),
            ),
        )
        spaces.replaceCatalogNow(space, first)
        spaces.replaceCatalogNow(
            other,
            SpaceCatalog(
                mapOf(roomA to RoomType.TEXT_CHANNEL),
                emptyMap(),
                emptySet(),
                emptySet(),
                emptyList(),
                emptyMap()
            )
        )

        assertEquals(first, spaces.catalogOf(space))
        assertEquals(setOf(space, other), spaces.spacesLinking(roomA).toSet())
        assertEquals(listOf(space), spaces.spacesLinking(roomB))

        val second = SpaceCatalog(
            mapOf(roomA to RoomType.TEXT_CHANNEL),
            emptyMap(),
            emptySet(),
            emptySet(),
            emptyList(),
            emptyMap()
        )
        spaces.replaceCatalogNow(space, second)

        assertEquals(second, spaces.catalogOf(space))
        assertEquals(setOf(space, other), spaces.spacesLinking(roomA).toSet())
        assertTrue(spaces.spacesLinking(roomB).isEmpty())
    }

    @Test
    fun catalogOf_unknownSpace_isEmpty() = runTest {
        connection = openMemoryDatabase()
        val spaces = DefaultSpaceRepository(connection!!.database)

        assertEquals(
            SpaceCatalog(emptyMap(), emptyMap(), emptySet(), emptySet(), emptyList(), emptyMap()),
            spaces.catalogOf(newSpace())
        )
    }

    private fun offer(space: SpaceId, inviter: String, at: Long) = StoredSpaceOffer(
        spaceId = space,
        inviter = AccountId(inviter),
        controlParents = listOf(newNode(), newNode()),
        roomParents = mapOf(newRoom() to listOf(newNode()), newRoom() to emptyList()),
        candidates = listOf(AccountId("c1"), AccountId("c2")),
        nameHint = "Club",
        receivedAt = epochSeconds(at),
    )

    @Test
    fun upsertOffer_roundTripsAndReplacesSameInviter() = runTest {
        connection = openMemoryDatabase()
        val spaces = DefaultSpaceRepository(connection!!.database)
        val space = newSpace()
        val first = offer(space, "alice", 10)
        spaces.upsertOffer(first)
        assertEquals(first, spaces.offer(space, AccountId("alice")))

        val replacement = offer(space, "alice", 20).copy(nameHint = null, candidates = emptyList())
        spaces.upsertOffer(replacement)

        assertEquals(listOf(replacement), spaces.offers())
        assertNull(spaces.offer(space, AccountId("bob")))
    }

    @Test
    fun deleteOffers_byInviterBySpaceAndByAge_removeExactlyThose() = runTest {
        connection = openMemoryDatabase()
        val spaces = DefaultSpaceRepository(connection!!.database)
        val s1 = newSpace()
        val s2 = newSpace()
        spaces.upsertOffer(offer(s1, "alice", 10))
        spaces.upsertOffer(offer(s1, "bob", 20))
        spaces.upsertOffer(offer(s2, "alice", 30))

        spaces.deleteOffer(s1, AccountId("alice"))
        assertEquals(listOf(AccountId("bob"), AccountId("alice")), spaces.offers().map { it.inviter })

        assertEquals(1, spaces.deleteOffersReceivedBefore(epochSeconds(25)))
        assertEquals(listOf(s2), spaces.offers().map { it.spaceId })

        spaces.deleteOffersOf(s2)
        assertTrue(spaces.offers().isEmpty())
    }
}
