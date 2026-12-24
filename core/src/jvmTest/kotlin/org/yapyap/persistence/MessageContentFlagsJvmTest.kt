package org.yapyap.persistence

import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.dag.VerificationState
import org.yapyap.orchestrator.store.DefaultMessageRepository
import org.yapyap.orchestrator.store.RoomContentFlags
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.MarkOp
import org.yapyap.testfixtures.epochSeconds
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

/** SQL contract of `selectRoomContentFlags` (docs/modules/friends/friends.md §5.1) through `MessageRepository.contentFlags`. */
class MessageContentFlagsJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val local = FixtureAccountId
    private val other = AccountId("other-account")
    private val room = RoomId(Uuid.random())
    private val otherRoom = RoomId(Uuid.random())
    private var tick = 0L

    private suspend fun openRepository(): DefaultMessageRepository {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, local, FixtureDevicePeerId)
        seedRoom(db, room)
        seedRoom(db, otherRoom)
        return DefaultMessageRepository(db)
    }

    private suspend fun store(
        repository: DefaultMessageRepository,
        payload: DagPayload,
        state: VerificationState = VerificationState.VERIFIED,
    ) {
        repository.insert(payload, isOrphaned = false, ancestryComplete = true, verificationState = state)
    }

    private fun text(sender: AccountId, in_: RoomId = room) = DagPayload.Text(
        messageId = MessageId(Uuid.random()),
        roomId = in_,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(++tick),
        text = "m$tick",
    )

    private fun call(sender: AccountId) = DagPayload.Call(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = emptyList(),
        createdAt = epochSeconds(++tick),
        change = CallChange.JOINED,
        boundary = true,
        authorSignature = byteArrayOf(1),
    )

    private fun reaction(sender: AccountId, target: MessageId) = DagPayload.Reaction(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = listOf(target),
        createdAt = epochSeconds(++tick),
        target = target,
        key = "k",
        op = MarkOp.ADD,
    )

    private fun pin(sender: AccountId, target: MessageId) = DagPayload.Pin(
        messageId = MessageId(Uuid.random()),
        roomId = room,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = listOf(target),
        createdAt = epochSeconds(++tick),
        target = target,
        op = MarkOp.ADD,
    )

    private fun roomEvent(sender: AccountId, parents: List<MessageId>, in_: RoomId = room) = DagPayload.RoomEvent(
        messageId = MessageId(Uuid.random()),
        roomId = in_,
        senderAccountId = sender,
        authorDeviceId = FixtureDevicePeerId,
        prevIds = parents,
        createdAt = epochSeconds(++tick),
        eventBytes = byteArrayOf(0),
    )

    private suspend fun flags(repository: DefaultMessageRepository): RoomContentFlags =
        repository.contentFlags(local)[room] ?: RoomContentFlags.NONE

    @Test
    fun contentFlags_roomWithNoMessages_isAbsent() = runTest {
        val repository = openRepository()

        assertEquals(emptyMap(), repository.contentFlags(local))
    }

    @Test
    fun contentFlags_verifiedTextByLocal_setsOwnContentOnly() = runTest {
        val repository = openRepository()
        store(repository, text(local))

        assertEquals(RoomContentFlags(ownContent = true, othersContent = false, ownStart = false, hasUnsupported = false), flags(repository))
    }

    @Test
    fun contentFlags_verifiedTextByOther_setsOthersContentOnly() = runTest {
        val repository = openRepository()
        store(repository, text(other))

        assertEquals(RoomContentFlags(ownContent = false, othersContent = true, ownStart = false, hasUnsupported = false), flags(repository))
    }

    @Test
    fun contentFlags_verifiedCallByLocalAndByOther_setsBoth() = runTest {
        val repository = openRepository()
        store(repository, call(local))
        store(repository, call(other))

        val result = flags(repository)

        assertEquals(true, result.ownContent)
        assertEquals(true, result.othersContent)
    }

    @Test
    fun contentFlags_reactionAndPinOnly_countsNoContent() = runTest {
        val repository = openRepository()
        val target = text(other)
        store(repository, target)
        store(repository, reaction(local, target.messageId))
        store(repository, pin(local, target.messageId))

        val result = flags(repository)

        assertEquals(false, result.ownContent)
        assertEquals(true, result.othersContent)
    }

    @Test
    fun contentFlags_reactionAndPinByOther_doNotSetOthersContent() = runTest {
        val repository = openRepository()
        val target = text(local)
        store(repository, target)
        store(repository, reaction(other, target.messageId))
        store(repository, pin(other, target.messageId))

        assertEquals(false, flags(repository).othersContent)
    }

    @Test
    fun contentFlags_nonGenesisRoomEventByLocal_doesNotSetOwnStartOrContent() = runTest {
        val repository = openRepository()
        val genesis = roomEvent(other, emptyList())
        store(repository, genesis)
        store(repository, roomEvent(local, listOf(genesis.messageId)))

        assertEquals(RoomContentFlags(ownContent = false, othersContent = false, ownStart = false, hasUnsupported = false), flags(repository))
    }

    @Test
    fun contentFlags_parentlessRoomEventByLocal_setsOwnStart() = runTest {
        val repository = openRepository()
        store(repository, roomEvent(local, emptyList()))

        assertEquals(true, flags(repository).ownStart)
    }

    @Test
    fun contentFlags_parentlessRoomEventByOther_doesNotSetOwnStart() = runTest {
        val repository = openRepository()
        store(repository, roomEvent(other, emptyList()))

        assertEquals(false, flags(repository).ownStart)
    }

    @Test
    fun contentFlags_pendingGenesisByLocal_doesNotSetOwnStart() = runTest {
        val repository = openRepository()
        store(repository, roomEvent(local, emptyList()), VerificationState.PENDING)

        assertEquals(false, flags(repository).ownStart)
    }

    @Test
    fun contentFlags_pendingAndRejectedText_countAsNoContent() = runTest {
        val repository = openRepository()
        store(repository, text(local), VerificationState.PENDING)
        store(repository, text(other), VerificationState.REJECTED)

        assertEquals(RoomContentFlags.NONE, flags(repository))
    }

    @Test
    fun contentFlags_unsupportedNode_setsHasUnsupportedWithoutContent() = runTest {
        val repository = openRepository()
        store(repository, text(other), VerificationState.UNSUPPORTED)

        assertEquals(RoomContentFlags(ownContent = false, othersContent = false, ownStart = false, hasUnsupported = true), flags(repository))
    }

    @Test
    fun contentFlags_globalRoomMessages_areExcluded() = runTest {
        val repository = openRepository()
        store(repository, text(local, RoomId.GLOBAL))

        assertEquals(emptyMap(), repository.contentFlags(local))
    }

    @Test
    fun contentFlags_severalRooms_areFlaggedSeparately() = runTest {
        val repository = openRepository()
        store(repository, text(local))
        store(repository, text(other, otherRoom))

        val all = repository.contentFlags(local)

        assertEquals(setOf(room, otherRoom), all.keys)
        assertEquals(true, all.getValue(room).ownContent)
        assertEquals(false, all.getValue(room).othersContent)
        assertEquals(false, all.getValue(otherRoom).ownContent)
        assertEquals(true, all.getValue(otherRoom).othersContent)
    }

    @Test
    fun contentFlags_roomIdGiven_returnsJustThatRoom() = runTest {
        val repository = openRepository()
        store(repository, text(local))
        store(repository, text(other, otherRoom))

        assertEquals(setOf(otherRoom), repository.contentFlags(local, otherRoom).keys)
    }

    @Test
    fun contentFlags_otherLocalAccount_swapsOwnAndOthers() = runTest {
        val repository = openRepository()
        store(repository, text(local))

        val seenByOther = repository.contentFlags(other).getValue(room)

        assertEquals(false, seenByOther.ownContent)
        assertEquals(true, seenByOther.othersContent)
    }
}
