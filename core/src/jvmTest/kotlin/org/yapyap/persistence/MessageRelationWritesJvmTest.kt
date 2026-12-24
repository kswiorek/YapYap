package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.identity.DefaultIdentityStore
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.DefaultRoomRepository
import org.yapyap.orchestrator.store.DirectRelationWrite
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.RelationValue
import org.yapyap.protocol.envelopes.RoomEventPayload
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** SQL contract of `selectDirectRoomEvents` (docs/modules/friends/friends.md §4.4) through `MessageRepository.relationWrites`. */
class MessageRelationWritesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val local = FixtureAccountId
    private lateinit var other: AccountId
    private val dm = RoomId(Uuid.random())
    private val otherDm = RoomId(Uuid.random())
    private val foreignDm = RoomId(Uuid.random())
    private val channel = RoomId(Uuid.random())
    private var tick = 0L

    private suspend fun openRepository(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, local, FixtureDevicePeerId)
        other = seedAccount(db, "relation-other")
        val third = seedAccount(db, "relation-third")
        val rooms = DefaultRoomRepository(db)
        for ((room, type) in listOf(dm to RoomType.DIRECT, otherDm to RoomType.DIRECT, channel to RoomType.TEXT_CHANNEL)) {
            rooms.ensureRoomExists(room, type, "")
            member(db, room, local)
        }
        rooms.ensureRoomExists(foreignDm, RoomType.DIRECT, "")
        member(db, foreignDm, other)
        member(db, foreignDm, third)
        return DefaultMessageRepository(db)
    }

    private suspend fun seedAccount(db: YapYapDatabase, id: String): AccountId {
        val account = AccountId(id)
        DefaultIdentityStore(db, DeviceType.DESKTOP)
            .upsertChainAccount(account, null, AccountRole.MEMBER, IdentityStatus.ACTIVE, id)
        return account
    }

    private fun member(db: YapYapDatabase, room: RoomId, account: AccountId) =
        db.roomQueries.insertRoomMember(
            room, account, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null, epochSeconds(1),
        )

    private suspend fun store(
        repository: DefaultMessageRepository,
        room: RoomId,
        author: AccountId,
        event: RoomEventPayload,
        state: VerificationState = VerificationState.VERIFIED,
    ): Long {
        val at = ++tick
        repository.insert(
            DagPayload.RoomEvent(
                messageId = MessageId(Uuid.random()),
                roomId = room,
                senderAccountId = author,
                authorDeviceId = FixtureDevicePeerId,
                prevIds = emptyList(),
                createdAt = epochSeconds(at),
                eventBytes = event.encode(),
            ),
            isOrphaned = false, ancestryComplete = true, verificationState = state,
        )
        return at
    }

    private fun relation(value: RelationValue) = RoomEventPayload.RelationSet(value)

    private fun created() = RoomEventPayload.RoomCreated(listOf(local, other), "", RoomType.DIRECT, null)

    @Test
    fun relationWrites_verifiedRelationSetsInADm_areReturnedWithAuthorValueAndTime() = runTest {
        val repository = openRepository()
        val first = store(repository, dm, local, relation(RelationValue.FRIEND))
        val second = store(repository, dm, other, relation(RelationValue.DECLINED))

        assertEquals(
            setOf(
                DirectRelationWrite(dm, local, RelationValue.FRIEND, epochSeconds(first)),
                DirectRelationWrite(dm, other, RelationValue.DECLINED, epochSeconds(second)),
            ),
            repository.relationWrites(local).toSet(),
        )
    }

    @Test
    fun relationWrites_genesisAndOtherEvents_areSkipped() = runTest {
        val repository = openRepository()
        store(repository, dm, other, created())
        store(repository, dm, other, RoomEventPayload.MemberJoin())

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_notVerified_areSkipped() = runTest {
        val repository = openRepository()
        store(repository, dm, other, relation(RelationValue.FRIEND), VerificationState.REJECTED)
        store(repository, dm, other, relation(RelationValue.FRIEND), VerificationState.UNSUPPORTED)
        store(repository, dm, other, relation(RelationValue.FRIEND), VerificationState.PENDING)

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_roomThatIsNotDirect_isSkipped() = runTest {
        val repository = openRepository()
        store(repository, channel, other, relation(RelationValue.FRIEND))

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_dmWithoutLocalMemberRow_isSkipped() = runTest {
        val repository = openRepository()
        store(repository, foreignDm, other, relation(RelationValue.FRIEND))

        assertEquals(emptyList(), repository.relationWrites(local))
    }

    @Test
    fun relationWrites_withRoomId_returnsThatRoomOnly() = runTest {
        val repository = openRepository()
        val at = store(repository, dm, other, relation(RelationValue.BLOCKED))
        store(repository, otherDm, other, relation(RelationValue.FRIEND))

        assertEquals(
            listOf(DirectRelationWrite(dm, other, RelationValue.BLOCKED, epochSeconds(at))),
            repository.relationWrites(local, dm),
        )
        assertEquals(2, repository.relationWrites(local).size)
    }
}
