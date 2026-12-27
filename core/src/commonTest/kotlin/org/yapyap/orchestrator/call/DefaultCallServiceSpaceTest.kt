@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.media.AudioOptions
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.store.RoomMember
import org.yapyap.orchestrator.store.RoomSettings
import org.yapyap.orchestrator.store.SpaceCatalog
import org.yapyap.protocol.AccessBit
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.SpaceId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.routing.router.CallHandle
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

/** How the call service follows a space room's types and access bits (docs/modules/spaces/spaces.md §C.1, I15). */
class DefaultCallServiceSpaceTest {

    private val local = AccountId("space-call-local")
    private val peer = AccountId("space-call-peer")
    private val spaceOwner = AccountId("space-call-owner")
    private val spaceRepository = FakeSpaceRepository()

    private val space = SpaceId(RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000b0")))
    private val spaceText = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000b1"))
    private val spaceVoice = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000b2"))
    private val standaloneText = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000b3"))

    private val handle = CallHandle(Uuid.parse("00000000-0000-4000-8000-0000000000b1"))

    private val listenOnly = setOf(AccessBit.READ)
    private val speaker = setOf(AccessBit.READ, AccessBit.WRITE)

    private fun TestScope.harness(rooms: FakeRoomRepository) =
        CallHarness(this, local, rooms, spaces = spaceRepository)

    private suspend fun FakeRoomRepository.spaceRoom(
        roomId: RoomId,
        type: RoomType,
        bitsByAccount: Map<AccountId, Set<AccessBit>>
    ) =
        commitFold(
            roomId = roomId,
            name = "room",
            type = type,
            spaceId = space,
            settings = RoomSettings.STANDALONE,
            members = listOf(RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)) +
                    bitsByAccount.map { (account, bits) ->
                        RoomMember(account, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, accessBits = bits)
                    },
            boundaries = emptyMap(),
        )

    private suspend fun rooms(localBits: Set<AccessBit>, peerBits: Set<AccessBit> = speaker): FakeRoomRepository {
        val rooms = FakeRoomRepository(members = mapOf(standaloneText to listOf(local, peer)))
        rooms.ensureRoomExists(standaloneText, RoomType.TEXT_CHANNEL, "standalone")
        rooms.spaceRoom(spaceText, RoomType.TEXT_CHANNEL, mapOf(local to speaker, peer to speaker))
        rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to localBits, peer to peerBits))
        rooms.commitFold(
            roomId = space.roomId,
            name = "space",
            type = RoomType.SPACE_CONTROL,
            spaceId = null,
            settings = RoomSettings.STANDALONE,
            members = listOf(RoomMember(spaceOwner, RoomMemberRole.OWNER, RoomMemberStatus.ACTIVE)),
            boundaries = emptyMap(),
        )
        spaceRepository.catalogs[space] = SpaceCatalog(
            links = mapOf(spaceText to RoomType.TEXT_CHANNEL, spaceVoice to RoomType.VOICE_CHANNEL),
            access = emptyMap(),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        )
        return rooms
    }

    private fun peerPresence(roomId: RoomId, h: CallHarness) = presence(peer, handle, roomId, h.clock.now())

    @Test
    fun join_spaceTextChannel_isRefusedRoomGone() = runTest {
        val h = harness(rooms(speaker))

        val result = h.service.join(spaceText)

        assertEquals(Outcome.Refused(JoinRefusal.ROOM_GONE), result)
        assertTrue(h.carrier.sends.isEmpty())
    }

    @Test
    fun join_textChannelClaimingASpaceWithoutTheLink_joinsByItsType() = runTest {
        val rooms = rooms(speaker)
        spaceRepository.catalogs[space] = SpaceCatalog(
            links = emptyMap(),
            access = emptyMap(),
            archivedRooms = emptySet(),
            formerOwners = emptySet(),
            roles = emptyList(),
            assignments = emptyMap(),
        )
        val h = harness(rooms)

        assertEquals(Outcome.Published, h.service.join(spaceText))
    }

    @Test
    fun join_standaloneTextChannel_stillJoins() = runTest {
        val h = harness(rooms(speaker))

        assertEquals(Outcome.Published, h.service.join(standaloneText))
    }

    @Test
    fun join_spaceVoiceChannelWithReadOnly_joinsAndStaysMuted() = runTest {
        val h = harness(rooms(listenOnly))

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        val result = h.service.join(spaceVoice)
        h.settle()

        assertEquals(Outcome.Published, result)
        assertEquals(false, h.media.enabledBySource[h.media.openedMics.single()])
        assertTrue(h.carrier.sends.single().presence.flags.muted)
        assertTrue(h.service.current.value!!.self.muted)
    }

    @Test
    fun join_spaceVoiceChannelWithWrite_microphoneIsOn() = runTest {
        val h = harness(rooms(speaker))

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(spaceVoice)
        h.settle()

        assertEquals(true, h.media.enabledBySource[h.media.openedMics.single()])
        assertEquals(false, h.carrier.sends.single().presence.flags.muted)
    }

    @Test
    fun accessChanged_writeRevokedInTheCallsRoom_mutesTheMicrophone() = runTest {
        val h = harness(rooms(speaker))
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(spaceVoice)
        h.settle()

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to listenOnly, peer to speaker))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.settle()

        assertEquals(false, h.media.enabledBySource[h.media.openedMics.single()])
        assertTrue(h.carrier.sends.last().presence.flags.muted)
    }

    @Test
    fun accessChanged_writeGrantedAgain_unmutesTheMicrophone() = runTest {
        val h = harness(rooms(listenOnly))
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(spaceVoice)
        h.settle()

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to speaker, peer to speaker))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.settle()

        assertEquals(true, h.media.enabledBySource[h.media.openedMics.single()])
    }

    @Test
    fun audioStream_fromAccountWithoutWrite_isNotPlayed() = runTest {
        val h = harness(rooms(speaker, peerBits = listenOnly))
        h.service.join(spaceVoice)
        h.carrier.emit(peerPresence(spaceVoice, h))
        h.settle()
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handle to mapOf(stream to SourceKind.MIC))

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_fromAccountWithWrite_isPlayed() = runTest {
        val h = harness(rooms(speaker))
        h.service.join(spaceVoice)
        h.carrier.emit(peerPresence(spaceVoice, h))
        h.settle()
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handle to mapOf(stream to SourceKind.MIC))

        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_speakerLosesWriteMidCall_stopsBeingPlayed() = runTest {
        val h = harness(rooms(speaker))
        h.service.join(spaceVoice)
        h.carrier.emit(peerPresence(spaceVoice, h))
        h.settle()
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handle to mapOf(stream to SourceKind.MIC))

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to speaker, peer to listenOnly))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.settle()

        assertEquals(false, h.media.enabledByStream[stream])
    }
}
