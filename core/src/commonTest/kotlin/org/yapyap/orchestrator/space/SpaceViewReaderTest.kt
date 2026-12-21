package org.yapyap.orchestrator.space

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid

class SpaceViewReaderTest {

    private val rooms = FakeRoomRepository()
    private val spaceRepository = FakeSpaceRepository()
    private val reader = SpaceViewReader(rooms, spaceRepository, DefaultCryptoProvider())
    private val spaceId = SpaceId(RoomId(Uuid.random()))
    private val owner = AccountId("space-owner")

    private suspend fun commit(room: RoomId, type: RoomType, space: SpaceId?) = rooms.commitFold(
        roomId = room,
        name = "room",
        type = type,
        spaceId = space,
        settings = RoomSettings.STANDALONE,
        members = listOf(RoomMember(owner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)),
        boundaries = emptyMap(),
    )

    /** Commits the space's control room and a catalog linking [linked] with their types. */
    private suspend fun commitControl(linked: Map<RoomId, RoomType>) {
        commit(spaceId.roomId, RoomType.SPACE_CONTROL, null)
        spaceRepository.catalogs[spaceId] = SpaceCatalog(
            links = linked,
            access = emptyMap(),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        )
    }

    private suspend fun policyOf(room: RoomId): RoomPolicy = reader.policyOf(checkNotNull(rooms.roomOf(room)))

    @Test
    fun policyOf_standaloneTextRoom_isStandaloneAndHoldsCalls() = runTest {
        val room = RoomId(Uuid.random())
        commit(room, RoomType.TEXT_CHANNEL, null)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = false, isStandalone = true, holdsCalls = true),
            policyOf(room),
        )
    }

    @Test
    fun policyOf_standaloneDirectRoom_isStandaloneAndHoldsCalls() = runTest {
        val room = RoomId(Uuid.random())
        commit(room, RoomType.DIRECT, null)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = false, isStandalone = true, holdsCalls = true),
            policyOf(room),
        )
    }

    @Test
    fun policyOf_controlRoom_isControlAndNeitherStandaloneNorCallRoom() = runTest {
        commitControl(emptyMap())

        val policy = policyOf(spaceId.roomId)

        assertEquals(
            RoomPolicy(isControlRoom = true, isLinked = false, isStandalone = false, holdsCalls = false),
            policy,
        )
        assertEquals(true, policy.isSpaceRoom)
    }

    @Test
    fun policyOf_linkedTextChannel_isLinkedAndHoldsNoCalls() = runTest {
        val room = RoomId(Uuid.random())
        commitControl(mapOf(room to RoomType.TEXT_CHANNEL))
        commit(room, RoomType.TEXT_CHANNEL, spaceId)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = true, isStandalone = false, holdsCalls = false),
            policyOf(room),
        )
    }

    @Test
    fun policyOf_linkedVoiceChannel_holdsCalls() = runTest {
        val room = RoomId(Uuid.random())
        commitControl(mapOf(room to RoomType.VOICE_CHANNEL))
        commit(room, RoomType.VOICE_CHANNEL, spaceId)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = true, isStandalone = false, holdsCalls = true),
            policyOf(room),
        )
    }

    @Test
    fun policyOf_roomClaimingASpaceWithoutTheLink_isStandalone() = runTest {
        val room = RoomId(Uuid.random())
        commitControl(emptyMap())
        commit(room, RoomType.TEXT_CHANNEL, spaceId)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = false, isStandalone = true, holdsCalls = true),
            policyOf(room),
        )
    }

    @Test
    fun policyOf_roomOfASpaceWhoseControlIsNotHeld_isNeitherStandaloneNorLinked() = runTest {
        val room = RoomId(Uuid.random())
        commit(room, RoomType.TEXT_CHANNEL, spaceId)

        assertEquals(
            RoomPolicy(isControlRoom = false, isLinked = false, isStandalone = false, holdsCalls = true),
            policyOf(room),
        )
    }
}
