@file:OptIn(ExperimentalCoroutinesApi::class)

package org.yapyap.orchestrator.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.media.AudioOptions
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.space.SpaceViewReader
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
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.testfixtures.FakeClock
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeOwnDevices
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.NoopRoomEventProjector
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

    private class Harness(
        val scope: TestScope,
        val clock: FakeClock,
        val carrier: RecordingCallCarrier,
        val media: RecordingCallMedia,
        val rooms: FakeRoomRepository,
        val roomChanges: MutableSharedFlow<RoomStateChange>,
        val service: DefaultCallService,
    )

    private fun TestScope.harness(rooms: FakeRoomRepository): Harness {
        val clock = FakeClock()
        val carrier = RecordingCallCarrier()
        val media = RecordingCallMedia()
        val roomChanges = MutableSharedFlow<RoomStateChange>(extraBufferCapacity = 64)
        val config = MutableStateFlow(OrchestratorConfig())
        val service = DefaultCallService(
            callCarrier = carrier,
            ownDevices = FakeOwnDevices(),
            media = media,
            log = RecordingCallLog(),
            localCallState = LocalCallState(rooms, clock, config),
            roomRepository = rooms,
            roomChanges = roomChanges,
            localIdentity = FakeLocalIdentity(local),
            config = config,
            clock = clock,
            spaceViews = SpaceViewReader(rooms, spaceRepository, DefaultCryptoProvider()),
            roomEvents = NoopRoomEventProjector(),
        )
        service.start(backgroundScope)
        runCurrent()
        return Harness(this, clock, carrier, media, rooms, roomChanges, service)
    }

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

    private fun presence(roomId: RoomId, h: Harness) = CallInbound.Presence(
        account = peer,
        handle = handle,
        device = deviceIdOf(1),
        presence = SystemPayload.CallPresence(
            roomId = roomId,
            state = CallPresenceState.JOINED,
            joinedAgoMillis = 0,
            flags = CallFlags(),
            watching = emptyList(),
            intervalMillis = 15_000,
            sentAt = h.clock.now(),
        ),
        receivedAt = h.clock.now(),
    )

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
        h.scope.runCurrent()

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
        h.scope.runCurrent()

        assertEquals(true, h.media.enabledBySource[h.media.openedMics.single()])
        assertEquals(false, h.carrier.sends.single().presence.flags.muted)
    }

    @Test
    fun accessChanged_writeRevokedInTheCallsRoom_mutesTheMicrophone() = runTest {
        val h = harness(rooms(speaker))
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(spaceVoice)
        h.scope.runCurrent()

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to listenOnly, peer to speaker))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.scope.runCurrent()

        assertEquals(false, h.media.enabledBySource[h.media.openedMics.single()])
        assertTrue(h.carrier.sends.last().presence.flags.muted)
    }

    @Test
    fun accessChanged_writeGrantedAgain_unmutesTheMicrophone() = runTest {
        val h = harness(rooms(listenOnly))
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(spaceVoice)
        h.scope.runCurrent()

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to speaker, peer to speaker))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.scope.runCurrent()

        assertEquals(true, h.media.enabledBySource[h.media.openedMics.single()])
    }

    @Test
    fun audioStream_fromAccountWithoutWrite_isNotPlayed() = runTest {
        val h = harness(rooms(speaker, peerBits = listenOnly))
        h.service.join(spaceVoice)
        h.carrier.emit(presence(spaceVoice, h))
        h.scope.runCurrent()
        val stream = RemoteStreamId(Uuid.random())

        h.carrier.inboundStreams.value = mapOf(handle to mapOf(stream to SourceKind.MIC))
        h.scope.runCurrent()

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_fromAccountWithWrite_isPlayed() = runTest {
        val h = harness(rooms(speaker))
        h.service.join(spaceVoice)
        h.carrier.emit(presence(spaceVoice, h))
        h.scope.runCurrent()
        val stream = RemoteStreamId(Uuid.random())

        h.carrier.inboundStreams.value = mapOf(handle to mapOf(stream to SourceKind.MIC))
        h.scope.runCurrent()

        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_speakerLosesWriteMidCall_stopsBeingPlayed() = runTest {
        val h = harness(rooms(speaker))
        h.service.join(spaceVoice)
        h.carrier.emit(presence(spaceVoice, h))
        h.scope.runCurrent()
        val stream = RemoteStreamId(Uuid.random())
        h.carrier.inboundStreams.value = mapOf(handle to mapOf(stream to SourceKind.MIC))
        h.scope.runCurrent()

        h.rooms.spaceRoom(spaceVoice, RoomType.VOICE_CHANNEL, mapOf(local to speaker, peer to listenOnly))
        h.roomChanges.emit(RoomStateChange.AccessChanged(spaceVoice))
        h.scope.runCurrent()

        assertEquals(false, h.media.enabledByStream[stream])
    }
}
