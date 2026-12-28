package org.yapyap.orchestrator.space

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId

class SpaceViewReaderTest {

    private val world = ServiceWorld()
    private val reader = SpaceViewReader(world.stores.rooms, world.stores.spaces, DefaultCryptoProvider())
    private val spaceId = SpaceId(RoomId(Uuid.random()))
    private val owner = listOf(RoomMember(AccountId("space-owner"), RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE))

    @BeforeTest
    fun seedOwner() = runTest { world.account(owner.single().accountId) }

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun commit(room: RoomId, type: RoomType, space: SpaceId?) =
        world.commitRoom(room, type, owner, space = space)

    /** Commits the space's control room with a catalog linking [linked] with their types. */
    private suspend fun commitControl(linked: Map<RoomId, RoomType>) = world.commitRoom(
        spaceId.roomId,
        RoomType.SPACE_CONTROL,
        owner,
        catalog = SpaceCatalog(
            links = linked,
            access = emptyMap(),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        ),
    )

    private suspend fun policyOf(room: RoomId): RoomPolicy = reader.policyOf(checkNotNull(world.stores.rooms.roomOf(room)))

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
