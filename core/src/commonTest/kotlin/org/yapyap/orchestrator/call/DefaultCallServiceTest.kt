package org.yapyap.orchestrator.call

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.yapyap.media.AudioOptions
import org.yapyap.media.Bitrate
import org.yapyap.media.MediaDeviceId
import org.yapyap.media.VideoLimit
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.fold.room.RoomStateChange
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.call.AudioLevels
import org.yapyap.orchestrator.runtime.call.CallPeer
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.JoinRefusal
import org.yapyap.orchestrator.runtime.call.RingOut
import org.yapyap.orchestrator.runtime.call.PublishRefusal
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomMemberRole
import org.yapyap.protocol.RoomMemberStatus
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.CallChange
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.CallVideoLimit
import org.yapyap.protocol.envelopes.CallWatch
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.WatchedSource
import org.yapyap.routing.router.CallAudioLevels
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.PeerConnectionState
import org.yapyap.testfixtures.FakeRoomRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

class DefaultCallServiceTest {

    private val local = AccountId("call-local-account")
    private val peer = AccountId("call-peer-account")
    private val other = AccountId("call-other-account")

    private val textRoom = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000a1"))
    private val otherTextRoom = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000a2"))
    private val voiceRoom = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000a3"))
    private val peerOnlyRoom = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000a4"))
    private val unknownRoom = RoomId(Uuid.parse("6f1c2a3e-0000-4000-8000-0000000000a5"))

    private val handleA = CallHandle(Uuid.parse("00000000-0000-4000-8000-00000000000a"))
    private val handleB = CallHandle(Uuid.parse("00000000-0000-4000-8000-00000000000b"))
    private val handleC = CallHandle(Uuid.parse("00000000-0000-4000-8000-00000000000c"))

    /** Text room with local and peer, voice room with local and peer, and a text room where local is not a member. */
    private suspend fun standardRooms(): FakeRoomRepository {
        val rooms = FakeRoomRepository(
            members = mapOf(
                textRoom to listOf(local, peer),
                otherTextRoom to listOf(local, peer),
                voiceRoom to listOf(local, peer),
                peerOnlyRoom to listOf(peer),
            ),
        )
        rooms.ensureRoomExists(textRoom, RoomType.TEXT_CHANNEL, "text")
        rooms.ensureRoomExists(otherTextRoom, RoomType.TEXT_CHANNEL, "other text")
        rooms.ensureRoomExists(voiceRoom, RoomType.VOICE_CHANNEL, "voice")
        rooms.ensureRoomExists(peerOnlyRoom, RoomType.TEXT_CHANNEL, "peer only")
        return rooms
    }

    /** A DM of [local] and [peer], with both seated `ACTIVE` as its genesis does. */
    private suspend fun directRooms(): Pair<FakeRoomRepository, RoomId> {
        val room = RoomId(Uuid.random())
        val rooms = FakeRoomRepository()
        rooms.ensureRoomExists(room, RoomType.DIRECT, "")
        rooms.upsertMember(room, local, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        rooms.upsertMember(room, peer, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        return rooms to room
    }

    private fun TestScope.harness(
        rooms: FakeRoomRepository,
        config: OrchestratorConfig = OrchestratorConfig(),
    ) = CallHarness(this, local, rooms, config)

    // --- joining and leaving -------------------------------------------------------------------------------

    @Test
    fun join_activeMember_publishesJoinedToRoomMembers_andSetsCurrent() = runTest {
        val rooms = standardRooms()
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.REMOVED, null)
        val h = harness(rooms)

        val result = h.service.join(textRoom)
        h.settle()

        assertEquals(Outcome.Published, result)
        assertEquals(setOf(local, peer), h.carrier.sends.flatMap { it.targets }.toSet())
        h.carrier.sends.forEach { sent ->
            assertEquals(textRoom, sent.presence.roomId)
            assertEquals(CallPresenceState.JOINED, sent.presence.state)
        }
        assertEquals(
            CurrentCall(
                textRoom,
                SelfCallState(muted = false, deafened = false, transmitting = true, published = emptyMap(), watching = emptyMap(), microphone = true),
                emptyList(),
                RingOut.CONNECTING,
            ),
            h.service.current.value
        )
    }

    @Test
    fun join_startsCallInRingingRoom_wakesOtherMembersButNotOurOwnDevices() = runTest {
        val h = harness(standardRooms())

        h.service.join(textRoom)
        h.settle()

        assertEquals(
            listOf(setOf(peer) to h.config.value.callRingWindow, setOf(local) to null),
            h.carrier.sends.map { it.targets to it.ringingFor },
        )
    }

    @Test
    fun join_callAlreadyInProgress_wakesNobody() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.service.join(textRoom)
        h.settle()

        assertTrue(h.carrier.sends.isNotEmpty())
        assertTrue(h.carrier.sends.none { it.ringingFor != null })
    }

    @Test
    fun join_voiceChannel_wakesNobody() = runTest {
        val h = harness(standardRooms())

        h.service.join(voiceRoom)
        h.settle()

        assertEquals(listOf(setOf(local, peer)), h.carrier.sends.map { it.targets })
        assertTrue(h.carrier.sends.none { it.ringingFor != null })
    }

    @Test
    fun ringOut_confirmedByADeviceOfTheirs_ringsUntilTheWindowEnds() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.settle()
        assertEquals(RingOut.CONNECTING, h.service.current.value?.ringOut)

        h.inbound(CallInbound.RingReceived(peer, handleA, textRoom))
        assertEquals(RingOut.RINGING, h.service.current.value?.ringOut)

        h.advanceSeconds(h.config.value.callRingWindow.inWholeSeconds.toInt() + 1)
        assertEquals(RingOut.UNANSWERED, h.service.current.value?.ringOut)
    }

    @Test
    fun ringOut_neverConfirmed_endsUnanswered() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.settle()

        h.advanceSeconds(h.config.value.callRingWindow.inWholeSeconds.toInt() + 1)

        assertEquals(RingOut.UNANSWERED, h.service.current.value?.ringOut)
    }

    @Test
    fun ringOut_answered_isOver_alsoOnceTheyLeft() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.settle()
        h.inbound(CallInbound.RingReceived(peer, handleA, textRoom))

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertNull(h.service.current.value?.ringOut)

        h.advanceSeconds(1)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT))
        assertNotNull(h.service.current.value)
        assertNull(h.service.current.value?.ringOut)
    }

    @Test
    fun ringOut_confirmationOfAnotherRoomsCall_changesNothing() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.service.join(otherTextRoom)
        h.settle()

        h.inbound(CallInbound.RingReceived(peer, handleA, textRoom))

        assertEquals(RingOut.CONNECTING, h.service.current.value?.ringOut)
    }

    @Test
    fun ringOut_voiceChannelOrACallInProgress_isNone() = runTest {
        val h = harness(standardRooms())
        h.service.join(voiceRoom)
        h.settle()
        assertNull(h.service.current.value?.ringOut)

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.service.join(textRoom)
        h.settle()
        assertNull(h.service.current.value?.ringOut)
    }

    @Test
    fun leave_andPresenceRefresh_wakeNobody() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.settle()
        val afterJoin = h.carrier.sends.size

        h.advanceSeconds(16)
        h.service.leave()
        h.settle()

        val later = h.carrier.sends.drop(afterJoin)
        assertTrue(later.any { it.presence.state == CallPresenceState.LEFT })
        assertTrue(later.none { it.ringingFor != null })
    }

    @Test
    fun join_directRoom_publishesJoinedToMembersAndSetsCurrent() = runTest {
        val (rooms, directRoom) = directRooms()
        val h = harness(rooms)

        val result = h.service.join(directRoom)
        h.settle()

        assertEquals(Outcome.Published, result)
        assertEquals(
            listOf(setOf(peer) to h.config.value.callRingWindow, setOf(local) to null),
            h.carrier.sends.map { it.targets to it.ringingFor },
        )
        h.carrier.sends.forEach { sent ->
            assertEquals(directRoom, sent.presence.roomId)
            assertEquals(CallPresenceState.JOINED, sent.presence.state)
        }
        assertEquals(directRoom, h.service.current.value?.roomId)
    }

    @Test
    fun join_notMember_isRefusedNotMember() = runTest {
        val h = harness(standardRooms())

        val result = h.service.join(peerOnlyRoom)
        h.settle()

        assertEquals(Outcome.Refused(JoinRefusal.NOT_MEMBER), result)
        assertTrue(h.carrier.sends.isEmpty())
        assertNull(h.service.current.value)
    }

    @Test
    fun join_unknownRoom_isRefusedRoomGone() = runTest {
        val h = harness(standardRooms())

        val result = h.service.join(unknownRoom)
        h.settle()

        assertEquals(Outcome.Refused(JoinRefusal.ROOM_GONE), result)
        assertTrue(h.carrier.sends.isEmpty())
        assertNull(h.service.current.value)
    }

    @Test
    fun join_anotherRoomWhileInACall_leavesTheFirst() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.join(otherTextRoom)
        h.settle()

        // A ringing start goes out twice: to the others with a wake, then to our own devices.
        val sequence = h.carrier.sends.map { it.presence.roomId to it.presence.state }
        assertEquals(
            listOf(
                textRoom to CallPresenceState.JOINED,
                textRoom to CallPresenceState.JOINED,
                textRoom to CallPresenceState.LEFT,
                otherTextRoom to CallPresenceState.JOINED,
                otherTextRoom to CallPresenceState.JOINED,
            ),
            sequence,
        )
        assertEquals(otherTextRoom, h.service.current.value?.roomId)
    }

    @Test
    fun leave_sendsLeft_andClearsCurrent() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.leave()
        h.settle()

        val last = h.carrier.sends.last()
        assertEquals(CallPresenceState.LEFT, last.presence.state)
        assertEquals(textRoom, last.presence.roomId)
        assertNull(h.service.current.value)
        assertFalse(h.service.calls.value.containsKey(textRoom))
    }

    // --- inbound presence ----------------------------------------------------------------------------------

    @Test
    fun inboundJoined_fromMember_showsInCalls() = runTest {
        val h = harness(standardRooms())

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        val call = h.service.calls.value[textRoom]
        assertEquals(listOf(peer), call?.participants?.map { it.account })
    }

    @Test
    fun inboundJoined_fromNonMember_isIgnored() = runTest {
        val h = harness(standardRooms())

        h.inbound(presence(other, handleA, textRoom, h.clock.now()))

        assertNull(h.service.calls.value[textRoom])
        assertTrue(h.service.ringing.value.isEmpty())
    }

    @Test
    fun inboundLeft_removesThatDeviceOnly() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        h.inbound(presence(peer, handleB, textRoom, h.clock.now(), device = 2))

        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT, device = 1))

        assertEquals(listOf(deviceIdOf(2)), h.service.current.value?.peers?.map { it.device })
    }

    @Test
    fun loggedOff_removesTheDeviceFromEveryCall() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.inbound(presence(peer, handleA, otherTextRoom, h.clock.now()))

        h.inbound(CallInbound.LoggedOff(peer, handleA))

        assertTrue(h.service.calls.value.isEmpty())
    }

    @Test
    fun presence_expiresAfterTwoAndAHalfIntervals() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), intervalMillis = 15_000))

        h.advanceSeconds(30)
        assertEquals(listOf(peer), h.service.calls.value[textRoom]?.participants?.map { it.account })

        h.advanceSeconds(8)
        assertNull(h.service.calls.value[textRoom])
    }

    // --- ringing -------------------------------------------------------------------------------------------

    @Test
    fun ringing_textRoomWithFreshCall_ringsUntilTheWindowEnds() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), joinedAgoMillis = 0))
        h.settle()
        assertEquals(setOf(textRoom), h.service.ringing.value)

        // Refreshed often enough that the presence itself doesn't expire.
        val window = h.config.value.callRingWindow.inWholeSeconds.toInt()
        var joinedAgo = 0
        for (next in (20 until window step 20) + (window - 1)) {
            h.advanceSeconds(next - joinedAgo)
            joinedAgo = next
            h.inbound(presence(peer, handleA, textRoom, h.clock.now(), joinedAgoMillis = joinedAgo * 1_000L))
            assertEquals(setOf(textRoom), h.service.ringing.value)
        }

        h.advanceSeconds(2)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), joinedAgoMillis = (joinedAgo + 2) * 1_000L))
        assertTrue(h.service.ringing.value.isEmpty())
        assertTrue(h.service.calls.value.containsKey(textRoom))
    }

    @Test
    fun ringing_answered_stopsBeforeTheMicrophoneOpens() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.inbound(presence(peer, handleB, otherTextRoom, h.clock.now()))
        assertEquals(setOf(textRoom, otherTextRoom), h.service.ringing.value)
        val opened = CompletableDeferred<Unit>()
        h.media.beforeMic = { opened.await() }

        val join = launch { h.service.join(textRoom) }
        h.settle()
        assertEquals(1, h.media.micOptions.size)
        assertEquals(setOf(otherTextRoom), h.service.ringing.value)

        opened.complete(Unit)
        join.join()
        assertEquals(textRoom, h.service.current.value?.roomId)
        assertEquals(setOf(otherTextRoom), h.service.ringing.value)
    }

    @Test
    fun ringing_secondCallAnswered_staysOverWhileTheFirstIsLeft() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, otherTextRoom, h.clock.now()))
        assertEquals(setOf(otherTextRoom), h.service.ringing.value)
        val opened = CompletableDeferred<Unit>()
        h.media.beforeMic = { opened.await() }

        val join = launch { h.service.join(otherTextRoom) }
        h.settle()
        assertTrue(h.service.ringing.value.isEmpty())
        h.advanceSeconds(2)
        assertTrue(h.service.ringing.value.isEmpty())

        opened.complete(Unit)
        join.join()
        assertEquals(otherTextRoom, h.service.current.value?.roomId)
    }

    @Test
    fun ringing_directRoomWithFreshCall_rings() = runTest {
        val (rooms, directRoom) = directRooms()
        val h = harness(rooms)

        h.inbound(presence(peer, handleA, directRoom, h.clock.now(), joinedAgoMillis = 0))
        h.settle()

        assertEquals(setOf(directRoom), h.service.ringing.value)
    }

    @Test
    fun ringing_voiceChannel_neverRings() = runTest {
        val h = harness(standardRooms())

        h.inbound(presence(peer, handleA, voiceRoom, h.clock.now()))

        assertTrue(h.service.calls.value.containsKey(voiceRoom))
        assertTrue(h.service.ringing.value.isEmpty())
    }

    @Test
    fun ringing_whenOwnAccountIsInTheCall_doesNotRing() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertTrue(h.service.ringing.value.isEmpty())
    }

    @Test
    fun ringing_whenOwnOtherDeviceIsInTheCall_doesNotRing() = runTest {
        val h = harness(standardRooms())

        h.inbound(presence(local, handleA, textRoom, h.clock.now(), device = 2))

        assertTrue(h.service.calls.value.containsKey(textRoom))
        assertTrue(h.service.ringing.value.isEmpty())
    }

    @Test
    fun decline_stopsRingingHereOnly_andAFreshCallRingsAgain() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(setOf(textRoom), h.service.ringing.value)

        h.service.decline(textRoom)
        h.settle()
        assertTrue(h.service.ringing.value.isEmpty())
        assertTrue(h.service.calls.value.containsKey(textRoom))

        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT))
        assertFalse(h.service.calls.value.containsKey(textRoom))

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(setOf(textRoom), h.service.ringing.value)
    }

    @Test
    fun leave_youngCallStillLive_doesNotRingBack_andTheNextCallRings() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.service.join(textRoom)
        h.settle()

        h.service.leave()
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertTrue(h.service.calls.value.containsKey(textRoom))
        assertTrue(h.service.ringing.value.isEmpty())

        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT))
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(setOf(textRoom), h.service.ringing.value)
    }

    @Test
    fun decline_youngCall_isToldTheOtherDevicesUntilTheCallEnds() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.service.decline(textRoom)
        h.settle()
        assertEquals(setOf(textRoom), h.ownDevices.declined)

        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT))
        assertEquals(emptySet(), h.ownDevices.declined)
    }

    @Test
    fun stop_declinedCall_isNotTakenBackOnTheOtherDevices() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.service.decline(textRoom)
        h.settle()

        h.service.stop()

        assertEquals(setOf(textRoom), h.ownDevices.declined)
    }

    @Test
    fun declinedElsewhere_ringingCall_stopsRingingHere_andIsNotToldOn() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()

        assertTrue(h.service.ringing.value.isEmpty())
        assertEquals(emptySet(), h.ownDevices.declined, "only the device it was declined on says so")
    }

    @Test
    fun declinedElsewhere_callNotHeardOfYet_neverRings_andTheNextCallDoes() = runTest {
        val h = harness(standardRooms())
        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()

        h.advanceSeconds(5)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertTrue(h.service.calls.value.containsKey(textRoom))
        assertTrue(h.service.ringing.value.isEmpty())

        h.ownDevices.declinedElsewhere.value = emptySet()
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), state = CallPresenceState.LEFT))
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(setOf(textRoom), h.service.ringing.value)
    }

    @Test
    fun declinedElsewhere_callNeverHeardOf_isForgottenAfterTheRingWindow() = runTest {
        val h = harness(standardRooms())
        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()

        h.advanceSeconds(h.config.value.callRingWindow.inWholeSeconds.toInt() + 1)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertEquals(setOf(textRoom), h.service.ringing.value)
    }

    @Test
    fun declinedElsewhere_secondCallNeverHeardOf_staysSilentForAWindowOfItsOwn() = runTest {
        val h = harness(standardRooms())
        val window = h.config.value.callRingWindow.inWholeSeconds.toInt()
        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()
        h.advanceSeconds(window - 5)
        h.ownDevices.declinedElsewhere.value = emptySet()
        h.settle()
        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()

        h.advanceSeconds(10)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertTrue(h.service.ringing.value.isEmpty())
    }

    @Test
    fun declinedElsewhere_callNeverHeardOfIsOver_theNextCallRings() = runTest {
        val h = harness(standardRooms())
        h.ownDevices.declinedElsewhere.value = setOf(textRoom)
        h.settle()
        h.ownDevices.declinedElsewhere.value = emptySet()
        h.settle()

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertEquals(setOf(textRoom), h.service.ringing.value)
    }

    // --- single device per call ----------------------------------------------------------------------------

    @Test
    fun singleDevice_ownOtherDeviceJoinsLater_leavesHere() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.advanceSeconds(1)

        h.inbound(presence(local, handleB, textRoom, h.clock.now(), device = 2))

        assertNull(h.service.current.value)
        val last = h.carrier.sends.last()
        assertEquals(CallPresenceState.LEFT, last.presence.state)
        assertEquals(textRoom, last.presence.roomId)
    }

    @Test
    fun singleDevice_leaveFanoutInFlight_presenceFromOtherRoomsStillApplied() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.advanceSeconds(1)
        val gate = CompletableDeferred<Unit>()
        h.carrier.sendGate = gate

        // Another device of our account joins later: the takeover leave starts and its fanout blocks.
        h.inbound(presence(local, handleB, textRoom, h.clock.now(), device = 2))
        h.settle()
        assertEquals(textRoom, h.service.current.value?.roomId)

        // The shared presence collector is free: a peer's presence in another room lands while the leave waits.
        h.inbound(presence(peer, handleC, otherTextRoom, h.clock.now()))
        assertTrue(h.service.calls.value.containsKey(otherTextRoom))

        gate.complete(Unit)
        h.settle()
        assertNull(h.service.current.value)
    }

    @Test
    fun singleDevice_disabled_ownOtherDeviceJoinsLater_staysInCall() = runTest {
        val h = harness(standardRooms(), OrchestratorConfig(singleDevicePerCall = false))
        h.service.join(textRoom)
        h.advanceSeconds(1)

        h.inbound(presence(local, handleB, textRoom, h.clock.now(), device = 2))

        assertEquals(textRoom, h.service.current.value?.roomId)
        assertTrue(h.carrier.sends.none { it.presence.state == CallPresenceState.LEFT })
    }

    // --- self flags ----------------------------------------------------------------------------------------

    @Test
    fun setDeafened_impliesMuted_andUndeafenRestoresSelfMute() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.setMuted(false)
        h.service.setDeafened(true)
        h.settle()

        assertEquals(SelfCallState(muted = true, deafened = true, transmitting = true, published = emptyMap(), watching = emptyMap(), microphone = true), h.service.current.value?.self)
        val deafenedSend = h.carrier.sends.last()
        assertEquals(CallPresenceState.JOINED, deafenedSend.presence.state)
        assertEquals(CallFlags(muted = true, deafened = true), deafenedSend.presence.flags)

        h.service.setDeafened(false)
        h.settle()

        assertEquals(SelfCallState(muted = false, deafened = false, transmitting = true, published = emptyMap(), watching = emptyMap(), microphone = true), h.service.current.value?.self)
        assertEquals(CallFlags(muted = false, deafened = false), h.carrier.sends.last().presence.flags)
    }

    // --- room membership changes ---------------------------------------------------------------------------

    @Test
    fun memberRemoved_dropsTheirPresence_andRemovingUsLeavesTheCall() = runTest {
        val rooms = standardRooms()
        // A third active member keeps the room's membership non-empty after both removals, so the LEFT is sent.
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        val h = harness(rooms)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(listOf(peer), h.service.calls.value[textRoom]?.participants?.map { it.account })

        h.rooms.removeMember(textRoom, peer)
        h.roomChanges.emit(RoomStateChange.MemberRemoved(textRoom, peer))
        h.settle()
        assertNull(h.service.calls.value[textRoom])

        h.service.join(textRoom)
        h.rooms.removeMember(textRoom, local)
        h.roomChanges.emit(RoomStateChange.MemberRemoved(textRoom, local))
        h.settle()

        assertNull(h.service.current.value)
        assertEquals(CallPresenceState.LEFT, h.carrier.sends.last().presence.state)
    }

    // --- merging devices of one account --------------------------------------------------------------------

    @Test
    fun calls_mergesDevicesOfOneAccount() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), flags = CallFlags(muted = true), device = 1))
        h.advanceSeconds(5)
        h.inbound(presence(peer, handleB, textRoom, h.clock.now(), flags = CallFlags(muted = false), device = 2))

        val merged = h.service.calls.value[textRoom]!!.participants.single()
        assertEquals(peer, merged.account)
        assertEquals(Instant.fromEpochSeconds(0), merged.joinedAt)
        assertFalse(merged.muted)

        h.inbound(presence(peer, handleB, textRoom, h.clock.now(), flags = CallFlags(muted = true), device = 2))

        val bothMuted = h.service.calls.value[textRoom]!!.participants.single()
        assertEquals(1, h.service.calls.value[textRoom]!!.participants.size)
        assertTrue(bothMuted.muted)
        assertEquals(Instant.fromEpochSeconds(0), bothMuted.joinedAt)
    }

    // --- media (docs/modules/av/design.md §12.4) -------------------------------------------------------------------

    @Test
    fun join_opensTheMicrophone_enabledUnderPushToTalk() = runTest {
        val h = harness(standardRooms())

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        h.settle()

        assertEquals(1, h.media.openedMics.size)
        assertEquals(true, h.media.enabledBySource[h.media.openedMics.single()])
    }

    @Test
    fun remoteJoined_routesTheMicrophoneToThatParticipantsHandle() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertEquals(mapOf(mic to setOf(handleA)), h.carrier.lastRoutes)
    }

    @Test
    fun remoteInAnotherRoom_isNotARouteTarget() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.inbound(presence(peer, handleB, otherTextRoom, h.clock.now()))

        assertEquals(emptyMap(), h.carrier.lastRoutes)
    }

    @Test
    fun setMuted_disablesTheMicrophone_andUnmuteEnablesIt() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()

        h.service.setMuted(true)
        assertEquals(false, h.media.enabledBySource[mic])

        h.service.setMuted(false)
        assertEquals(true, h.media.enabledBySource[mic])
    }

    @Test
    fun setDeafened_disablesReceivedAudioStreams() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))
        assertEquals(true, h.media.enabledByStream[stream])

        h.service.setDeafened(true)
        h.settle()

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun leave_closesTheMicrophone_clearsRoutes_andDisablesReceivedStreams() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.leave()
        h.settle()

        assertEquals(listOf(mic), h.media.closedSources)
        assertEquals(emptyMap(), h.carrier.lastRoutes)
        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun join_withoutMicrophone_joinsWithEmptyRoutes() = runTest {
        val h = harness(standardRooms())
        h.media.noMic = true

        val result = h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertEquals(Outcome.Published, result)
        assertEquals(textRoom, h.service.current.value?.roomId)
        assertEquals(emptyMap(), h.carrier.lastRoutes)
    }

    @Test
    fun join_anotherRoom_closesThePreviousMicrophoneAndOpensANewOne() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val first = h.media.openedMics.single()

        h.service.join(otherTextRoom)
        h.settle()

        assertEquals(listOf(first), h.media.closedSources)
        assertEquals(2, h.media.openedMics.size)
        assertNotEquals(first, h.media.openedMics.last())
    }

    // --- received audio gating -----------------------------------------------------------------------------

    @Test
    fun audioStream_fromParticipantInOurCall_enabled() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_arrivingBeforeItsPresence_disabledUntilPresenceArrives() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))
        assertEquals(false, h.media.enabledByStream[stream])

        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_fromParticipantInAnotherRoomsCall_disabled() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleB, otherTextRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleB to mapOf(stream to SourceKind.MIC))

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_whileDeafened_disabled_andUndeafenEnablesIt() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        h.service.setDeafened(true)
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))
        assertEquals(false, h.media.enabledByStream[stream])

        h.service.setDeafened(false)
        h.settle()
        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun screenAudioStream_enabledOnlyWhileWatchingTheScreen_andNotDeafened() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.SCREEN_AUDIO))
        assertEquals(false, h.media.enabledByStream[stream])

        h.service.watch(peer, SourceKind.SCREEN)
        h.settle()
        assertEquals(true, h.media.enabledByStream[stream])

        h.service.setDeafened(true)
        h.settle()
        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_userMutedAccount_disabled_andUnmuteEnablesIt() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.setUserMuted(peer, muted = true)
        h.settle()
        assertEquals(false, h.media.enabledByStream[stream])

        h.service.setUserMuted(peer, muted = false)
        h.settle()
        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun audioStream_deviceUnmutedWhileAccountMuted_enabledForThatDeviceOnly() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.setUserMuted(peer, muted = true)
        h.service.setUserMuted(peer, muted = false, device = deviceIdOf(1))
        h.settle()

        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun setUserVolume_micStream_reachesMedia() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.setUserVolume(peer, 0.5)
        h.settle()

        assertEquals(0.5, h.media.volumeByStream[stream])
    }

    @Test
    fun setUserVolume_deviceOverride_winsOverAccountVolume() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.setUserVolume(peer, 0.5)
        h.service.setUserVolume(peer, 1.5, device = deviceIdOf(1))
        h.settle()

        assertEquals(1.5, h.media.volumeByStream[stream])
    }

    @Test
    fun setUserVolume_reconnectWithNewStream_appliesVolumeAgain() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val first = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(first to SourceKind.MIC))
        h.service.setUserVolume(peer, 0.5)
        h.settle()

        val second = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(second to SourceKind.MIC))

        assertEquals(0.5, h.media.volumeByStream[second])
    }

    @Test
    fun setStreamVolume_screenAudio_reachesMediaButNotMic() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val mic = RemoteStreamId(Uuid.random())
        val screenAudio = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(mic to SourceKind.MIC, screenAudio to SourceKind.SCREEN_AUDIO))

        h.service.setStreamVolume(peer, 2.0)
        h.settle()

        assertEquals(2.0, h.media.volumeByStream[screenAudio])
        assertNull(h.media.volumeByStream[mic])
    }

    @Test
    fun setUserVolume_whileMuted_appliedAndStreamStaysDisabled() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.setUserMuted(peer, muted = true)
        h.service.setUserVolume(peer, 0.25)
        h.settle()

        assertEquals(false, h.media.enabledByStream[stream])
        assertEquals(0.25, h.media.volumeByStream[stream])
    }

    @Test
    fun setUserVolume_aboveRange_throwsIllegalArgument() = runTest {
        val h = harness(standardRooms())

        assertFailsWith<IllegalArgumentException> { h.service.setUserVolume(peer, 2.5) }
    }

    @Test
    fun audioStream_leftTheCall_disabled() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        h.service.leave()
        h.settle()

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun cameraStream_notWatched_isSwitchedOff() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.CAMERA))

        assertEquals(false, h.media.enabledByStream[stream])
    }

    // --- push to talk --------------------------------------------------------------------------------------

    @Test
    fun setTransmitting_off_disablesTheMicrophone_andOnEnablesIt() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()

        h.service.setTransmitting(false)
        assertEquals(false, h.media.enabledBySource[mic])
        assertEquals(false, h.service.current.value?.self?.transmitting)

        h.service.setTransmitting(true)
        assertEquals(true, h.media.enabledBySource[mic])
        assertEquals(true, h.service.current.value?.self?.transmitting)
    }

    @Test
    fun setTransmitting_on_whileMuted_keepsTheMicrophoneDisabled() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.service.setMuted(true)

        h.service.setTransmitting(true)

        assertEquals(false, h.media.enabledBySource[mic])
        assertEquals(true, h.service.current.value?.self?.transmitting)
    }

    @Test
    fun setTransmitting_offBeforeJoin_theOpenedMicrophoneStartsDisabled() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.setTransmitting(false)

        h.service.join(textRoom)
        h.settle()

        val mic = h.media.openedMics.single()
        assertEquals(false, h.media.enabledBySource[mic])
        assertEquals(false, h.service.current.value?.self?.transmitting)
    }

    // --- peers and audio levels ----------------------------------------------------------------------------

    @Test
    fun peer_inOurCall_listedWithItsDeviceAndConnectingUntilReported() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))

        assertEquals(
            listOf(CallPeer(peer, deviceIdOf(1), PeerConnectionState.CONNECTING, emptyMap())),
            h.service.current.value?.peers,
        )
    }

    @Test
    fun peer_connectionReported_showsConnectedThenFailed() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))

        h.carrier.connections.value = mapOf(handleA to PeerConnectionState.CONNECTED)
        h.settle()
        assertEquals(PeerConnectionState.CONNECTED, h.service.current.value?.peers?.single()?.connection)

        h.carrier.connections.value = mapOf(handleA to PeerConnectionState.FAILED)
        h.settle()
        assertEquals(PeerConnectionState.FAILED, h.service.current.value?.peers?.single()?.connection)
    }

    @Test
    fun peer_audioStreamForItsHandle_isItsMicStream() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.MIC))

        assertEquals(mapOf(SourceKind.MIC to stream), h.service.current.value?.peers?.single()?.streams)
    }

    @Test
    fun peer_cameraStream_isListedAsCamera() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.CAMERA))

        assertEquals(mapOf(SourceKind.CAMERA to stream), h.service.current.value?.peers?.single()?.streams)
    }

    @Test
    fun peer_inAnotherRoomsCall_isNotListed() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.inbound(presence(peer, handleB, otherTextRoom, h.clock.now(), device = 1))

        assertEquals(emptyList(), h.service.current.value?.peers)
    }

    @Test
    fun audioLevels_inOurCall_mapsHandleToDeviceAndDropsHandlesNotInCall() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))

        h.carrier.audioLevels.value = CallAudioLevels(self = 0.3, byHandle = mapOf(handleA to 0.6, handleC to 0.9))
        h.settle()

        assertEquals(
            AudioLevels(self = 0.3f, selfSpeaking = false, peers = mapOf(deviceIdOf(1) to 0.6f)),
            h.service.audioLevels.value,
        )
    }

    @Test
    fun audioLevels_notInACall_areNone() = runTest {
        val h = harness(standardRooms())
        h.carrier.audioLevels.value = CallAudioLevels(self = 0.5, byHandle = mapOf(handleA to 0.5))
        h.settle()

        assertEquals(AudioLevels.NONE, h.service.audioLevels.value)
    }

    @Test
    fun audioLevels_afterLeave_areNone() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.carrier.audioLevels.value = CallAudioLevels(self = 0.5, byHandle = mapOf(handleA to 0.5))
        h.settle()

        h.service.leave()
        h.settle()

        assertEquals(AudioLevels.NONE, h.service.audioLevels.value)
    }

    // --- input device and processing -----------------------------------------------------------------------

    @Test
    fun setInput_passesTheDeviceToMedia() = runTest {
        val h = harness(standardRooms())
        val device = MediaDeviceId("mic:test")

        h.service.setInput(device, AudioOptions(), VoiceGate.PushToTalk)
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)

        assertEquals(listOf(device, null), h.media.captureDevices)
    }

    @Test
    fun setInput_newOptionsBeforeJoin_joinOpensTheMicWithThem() = runTest {
        val h = harness(standardRooms())
        val options = AudioOptions(noiseSuppression = false)

        h.service.setInput(null, options, VoiceGate.PushToTalk)
        h.service.join(textRoom)
        h.settle()

        assertEquals(options, h.media.micOptions.last())
    }

    @Test
    fun setInput_newOptionsInCall_reopensTheMic_andRoutesTheNewOne() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val old = h.media.openedMics.single()

        h.service.setInput(MediaDeviceId("mic:test"), AudioOptions(noiseSuppression = false), VoiceGate.PushToTalk)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        assertEquals(listOf(old), h.media.closedSources)
        assertEquals(2, h.media.openedMics.size)
        val new = h.media.openedMics.last()
        assertEquals(mapOf(new to setOf(handleA)), h.carrier.lastRoutes)
    }

    @Test
    fun setInput_newOptionsInCall_whileMuted_newMicStaysDisabled() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.service.setMuted(true)

        h.service.setInput(null, AudioOptions(noiseSuppression = false), VoiceGate.PushToTalk)
        h.settle()

        val new = h.media.openedMics.last()
        assertEquals(2, h.media.openedMics.size)
        assertEquals(false, h.media.enabledBySource[new])
    }

    @Test
    fun setInput_sameOptions_doesNotReopen() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.settle()

        assertEquals(1, h.media.openedMics.size)
        assertTrue(h.media.closedSources.isEmpty())
        assertEquals(1, h.media.micOptions.size)
    }

    // --- voice activity (docs/modules/av/design.md §8.3, §12.4.5) --------------------------------------------------

    @Test
    fun voiceActivity_noSpeech_micOff() = runTest {
        val h = harness(standardRooms())

        h.service.join(textRoom)
        h.settle()

        assertEquals(false, h.media.enabledBySource[h.media.openedMics.single()])
        assertEquals(listOf(VoiceGate.VoiceActivity()), h.media.speechGates)
    }

    @Test
    fun voiceActivity_speech_micOn() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.settle()

        h.media.speech.value = true
        h.settle()
        assertEquals(true, h.media.enabledBySource[mic])

        h.media.speech.value = false
        h.settle()
        assertEquals(false, h.media.enabledBySource[mic])
    }

    @Test
    fun voiceActivity_loudnessGate_readsTheCarriersMicLevel() = runTest {
        val h = harness(standardRooms())
        val gate = VoiceGate.VoiceActivity(voice = false, loudness = 0.1)
        h.service.setInput(null, AudioOptions(), gate)
        h.service.join(textRoom)
        h.settle()

        assertEquals(gate, h.media.speechGates.last())
        assertSame(h.carrier.micLevels, h.media.speechLevels)
    }

    @Test
    fun voiceActivity_speechWhileMuted_micStaysOff() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.service.setMuted(true)

        h.media.speech.value = true
        h.settle()

        assertEquals(false, h.media.enabledBySource[mic])
    }

    @Test
    fun pushToTalk_speechIgnored_followsTransmitting() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.settle()
        assertEquals(true, h.media.enabledBySource[mic])

        h.service.setTransmitting(false)
        h.media.speech.value = true
        h.settle()

        assertEquals(false, h.media.enabledBySource[mic])
        assertEquals(0, h.media.voiceListeners)

        h.service.setTransmitting(true)
        assertEquals(true, h.media.enabledBySource[mic])
    }

    @Test
    fun setInput_gateChangedMidCall_appliesAtOnce() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.settle()
        assertEquals(false, h.media.enabledBySource[mic])
        assertEquals(1, h.media.voiceListeners)

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.settle()

        assertEquals(1, h.media.openedMics.size)
        assertEquals(true, h.media.enabledBySource[mic])
        assertEquals(0, h.media.voiceListeners)
    }

    @Test
    fun audioLevels_selfSpeaking_followsGate() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.settle()
        assertEquals(false, h.service.audioLevels.value.selfSpeaking)

        h.media.speech.value = true
        h.settle()
        h.carrier.audioLevels.value = CallAudioLevels(self = 0.4, byHandle = emptyMap())
        h.settle()
        assertEquals(true, h.service.audioLevels.value.selfSpeaking)

        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        assertEquals(true, h.service.audioLevels.value.selfSpeaking)

        h.service.setTransmitting(false)
        assertEquals(false, h.service.audioLevels.value.selfSpeaking)
    }

    @Test
    fun leave_voiceActivity_stopsListening() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.media.speech.value = true
        h.settle()
        assertEquals(1, h.media.voiceListeners)

        h.service.leave()
        h.settle()

        assertEquals(0, h.media.voiceListeners)
        assertEquals(false, h.service.audioLevels.value.selfSpeaking)
    }

    // --- call log (docs/modules/av/design.md §6.1) -----------------------------------------------------------------

    @Test
    fun join_nobodyElseInTheCall_logsJoinedFirst() = runTest {
        val h = harness(standardRooms())

        h.service.join(textRoom)
        h.settle()

        assertEquals(listOf(LoggedCall(textRoom, CallChange.JOINED, boundary = true)), h.log.entries)
    }

    @Test
    fun join_someoneAlreadyInTheCall_logsJoinedNotFirst() = runTest {
        val h = harness(standardRooms())
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.service.join(textRoom)
        h.settle()

        assertEquals(listOf(LoggedCall(textRoom, CallChange.JOINED, boundary = false)), h.log.entries)
    }

    @Test
    fun leave_lastInTheCall_logsLeftLast() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.leave()
        h.settle()

        assertEquals(
            listOf(
                LoggedCall(textRoom, CallChange.JOINED, boundary = true),
                LoggedCall(textRoom, CallChange.LEFT, boundary = true),
            ),
            h.log.entries,
        )
    }

    @Test
    fun leave_othersStillIn_logsLeftNotLast() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.service.leave()
        h.settle()

        assertEquals(
            listOf(
                LoggedCall(textRoom, CallChange.JOINED, boundary = true),
                LoggedCall(textRoom, CallChange.LEFT, boundary = false),
            ),
            h.log.entries,
        )
    }

    @Test
    fun join_anotherRoom_logsLeftForTheFirstThenJoinedForTheSecond() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.join(otherTextRoom)
        h.settle()

        assertEquals(
            listOf(
                LoggedCall(textRoom, CallChange.JOINED, boundary = true),
                LoggedCall(textRoom, CallChange.LEFT, boundary = true),
                LoggedCall(otherTextRoom, CallChange.JOINED, boundary = true),
            ),
            h.log.entries,
        )
    }

    @Test
    fun memberRemoved_localAccountRemoved_leavesWithoutLogging() = runTest {
        val rooms = standardRooms()
        // A third active member keeps the room's membership non-empty after the removal, so the LEFT is sent.
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        val h = harness(rooms)
        h.service.join(textRoom)

        h.rooms.removeMember(textRoom, local)
        h.roomChanges.emit(RoomStateChange.MemberRemoved(textRoom, local))
        h.settle()

        assertNull(h.service.current.value)
        assertEquals(CallPresenceState.LEFT, h.carrier.sends.last().presence.state)
        assertEquals(listOf(LoggedCall(textRoom, CallChange.JOINED, boundary = true)), h.log.entries)
    }

    @Test
    fun singleDevice_leavesHere_logsLeftNotLast() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.advanceSeconds(1)

        h.inbound(presence(local, handleB, textRoom, h.clock.now(), device = 2))

        assertEquals(
            listOf(
                LoggedCall(textRoom, CallChange.JOINED, boundary = true),
                LoggedCall(textRoom, CallChange.LEFT, boundary = false),
            ),
            h.log.entries,
        )
    }

    // --- publishing and watching a camera or screen --------------------------------------------------------

    @Test
    fun publish_notInCall_refusedNotInCall() = runTest {
        val h = harness(standardRooms())
        val camera = h.openSource()

        val result = h.service.publish(SourceKind.CAMERA, camera)
        h.settle()

        assertEquals(Outcome.Refused(PublishRefusal.NOT_IN_CALL), result)
        assertTrue(h.carrier.sends.isEmpty())
        assertNull(h.service.current.value)
    }

    @Test
    fun publish_closedSource_refusedSourceClosed() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val camera = LocalSourceId(Uuid.random())

        val result = h.service.publish(SourceKind.CAMERA, camera)
        h.settle()

        assertEquals(Outcome.Refused(PublishRefusal.SOURCE_CLOSED), result)
        assertEquals(emptyMap(), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_camera_setsCameraFlagInSentPresenceAndSelfState() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val camera = h.openSource()

        val result = h.service.publish(SourceKind.CAMERA, camera)
        h.settle()

        assertEquals(Outcome.Published, result)
        val sent = h.carrier.sends.last().presence
        assertEquals(CallPresenceState.JOINED, sent.state)
        assertEquals(CallFlags(camera = true), sent.flags)
        assertEquals(mapOf(SourceKind.CAMERA to camera), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_screenTheSystemEnds_isUnpublishedAndSaidSo() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val screen = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        h.settle()

        h.media.endedSources.emit(screen)
        h.settle()

        assertEquals(emptyMap(), h.service.current.value?.self?.published)
        assertEquals(CallFlags(), h.carrier.sends.last().presence.flags)
    }

    @Test
    fun publish_screenSoundTheSystemEnds_theScreenGoesOn() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val screen = h.openSource()
        val sound = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        h.service.publish(SourceKind.SCREEN_AUDIO, sound)
        h.settle()

        h.media.endedSources.emit(sound)
        h.settle()

        assertEquals(mapOf(SourceKind.SCREEN to screen), h.service.current.value?.self?.published)
        assertFalse(screen in h.media.closedSources)
    }

    // --- a microphone that ends by itself ------------------------------------------------------------------

    @Test
    fun microphoneEnds_anotherOneIsOpenedAndRouted() = runTest {
        val h = harness(standardRooms())
        val options = AudioOptions(noiseSuppression = false)
        h.service.setInput(null, options, VoiceGate.PushToTalk)
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))

        h.media.endedSources.emit(h.media.openedMics.single())
        h.settle()

        assertEquals(2, h.media.openedMics.size)
        val next = h.media.openedMics.last()
        assertEquals(options, h.media.micOptions.last())
        assertEquals(mapOf(next to setOf(handleA)), h.carrier.lastRoutes)
        assertEquals(true, h.media.enabledBySource[next])
        assertEquals(true, h.service.current.value?.self?.microphone)
    }

    @Test
    fun microphoneEnds_whileMuted_theNextOneStaysOff() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        h.service.setMuted(true)

        h.media.endedSources.emit(h.media.openedMics.single())
        h.settle()

        assertEquals(false, h.media.enabledBySource[h.media.openedMics.last()])
    }

    @Test
    fun microphoneEnds_noOtherOne_theCallGoesOnListeningOnly() = runTest {
        val h = harness(standardRooms())
        h.service.setInput(null, AudioOptions(), VoiceGate.PushToTalk)
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now()))
        assertTrue(h.service.audioLevels.value.selfSpeaking)
        h.media.noMic = true

        h.media.endedSources.emit(h.media.openedMics.single())
        h.settle()

        assertEquals(textRoom, h.service.current.value?.roomId)
        assertEquals(false, h.service.current.value?.self?.microphone)
        assertFalse(h.service.audioLevels.value.selfSpeaking)
        assertEquals(emptyMap(), h.carrier.lastRoutes)
    }

    @Test
    fun microphoneEnds_theNextOneAtOnceToo_isNotReplacedAgain() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        repeat(2) {
            h.media.endedSources.emit(h.media.openedMics.last())
            h.settle()
        }

        assertEquals(2, h.media.openedMics.size)
        assertEquals(false, h.service.current.value?.self?.microphone)
    }

    @Test
    fun microphoneEnds_theNextOneMuchLater_isReplacedToo() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        repeat(2) {
            h.media.endedSources.emit(h.media.openedMics.last())
            h.settle()
            h.advanceSeconds(6)
        }

        assertEquals(3, h.media.openedMics.size)
        assertEquals(true, h.service.current.value?.self?.microphone)
    }

    @Test
    fun setInput_inACallWithoutAMicrophone_triesTheChoice() = runTest {
        val h = harness(standardRooms())
        h.media.noMic = true
        h.service.join(textRoom)
        assertEquals(false, h.service.current.value?.self?.microphone)
        h.media.noMic = false

        h.service.setInput(MediaDeviceId("mic:test"), AudioOptions(), VoiceGate.PushToTalk)
        h.settle()

        assertEquals(1, h.media.openedMics.size)
        assertEquals(true, h.service.current.value?.self?.microphone)
    }

    @Test
    fun publish_secondCamera_closesThePreviousOne() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val first = h.openSource()
        h.service.publish(SourceKind.CAMERA, first)
        val second = h.openSource()

        h.service.publish(SourceKind.CAMERA, second)
        h.settle()

        assertEquals(listOf(first), h.media.closedSources)
        assertEquals(mapOf(SourceKind.CAMERA to second), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_camera_routesOnlyToDevicesWatchingUs() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.inbound(
            presence(peer, handleA, textRoom, h.clock.now(), device = 1, watching = listOf(CallWatch(local, setOf(WatchedSource.CAMERA)))),
        )
        h.inbound(presence(peer, handleB, textRoom, h.clock.now(), device = 2))
        val camera = h.openSource()

        h.service.publish(SourceKind.CAMERA, camera)
        h.settle()

        assertEquals(setOf(handleA), h.carrier.lastRoutes[camera])
        assertEquals(setOf(handleA, handleB), h.carrier.lastRoutes[mic])
    }

    @Test
    fun publish_viewerTakesLess_onlyTheirVideoIsLimited() = runTest {
        val rooms = standardRooms()
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        val h = harness(rooms)
        val limited = LocalSourceId(Uuid.random())
        h.media.limitedIds[less] = limited
        h.service.join(textRoom)
        watchedBy(h, peer, handleA, device = 1, receiving = lessOnTheWire)
        watchedBy(h, other, handleB, device = 2)

        for (kind in listOf(SourceKind.SCREEN, SourceKind.CAMERA)) {
            val source = h.openSource()
            h.service.publish(kind, source)

            assertEquals(setOf(handleA), h.carrier.lastRoutes[limited], "$kind")
            assertEquals(setOf(handleB), h.carrier.lastRoutes[source], "$kind")
            h.service.unpublish(kind)
        }
    }

    @Test
    fun publish_viewersTakeTheSame_shareOneLimitedVideo() = runTest {
        val rooms = standardRooms()
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        val h = harness(rooms)
        val limited = LocalSourceId(Uuid.random())
        // Two limits that come to the same for this screen.
        h.media.limitedIds[less] = limited
        h.media.limitedIds[less.copy(maxBitrate = Bitrate(50_000_000))] = limited
        h.service.join(textRoom)
        watchedBy(h, peer, handleA, device = 1, receiving = lessOnTheWire)
        watchedBy(h, other, handleB, device = 2, receiving = lessOnTheWire.copy(maxBitrateBps = 50_000_000))
        val screen = h.openSource()

        h.service.publish(SourceKind.SCREEN, screen)

        assertEquals(setOf(handleA, handleB), h.carrier.lastRoutes[limited])
        assertFalse(screen in h.carrier.lastRoutes)
    }

    @Test
    fun publish_limitedVideoStillOpening_sendsItOnceItIsOpen() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        watchedBy(h, peer, handleA, device = 1, receiving = lessOnTheWire)
        val screen = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        assertEquals(setOf(less), h.media.limitsAsked[screen])
        assertFalse(screen in h.carrier.lastRoutes)

        val limited = LocalSourceId(Uuid.random())
        h.media.limitedIds[less] = limited
        h.media.limitedOpened.emit(Unit)
        h.settle()

        assertEquals(setOf(handleA), h.carrier.lastRoutes[limited])
    }

    @Test
    fun onPresence_viewerTakesTheWholeVideoAgain_isSentTheVideoItself() = runTest {
        val h = harness(standardRooms())
        h.media.limitedIds[less] = LocalSourceId(Uuid.random())
        h.service.join(textRoom)
        watchedBy(h, peer, handleA, device = 1, receiving = lessOnTheWire)
        val screen = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        h.advanceSeconds(1)

        watchedBy(h, peer, handleA, device = 1)

        assertEquals(setOf(handleA), h.carrier.lastRoutes[screen])
        assertEquals(setOf(VideoLimit.NONE), h.media.limitsAsked[screen])
    }

    @Test
    fun publish_screenSoundToAViewerWhoTakesLess_goesAsItIs() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        watchedBy(h, peer, handleA, device = 1, receiving = lessOnTheWire)
        h.service.publish(SourceKind.SCREEN, h.openSource())
        val sound = h.openSource().also { h.media.soundSources += it }

        h.service.publish(SourceKind.SCREEN_AUDIO, sound)

        assertEquals(setOf(handleA), h.carrier.lastRoutes[sound])
    }

    @Test
    fun setReceiveLimit_inACall_asksTheOthersForItAtOnce() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        assertEquals(CallVideoLimit(), h.carrier.sends.last().presence.receiving)

        h.service.setReceiveLimit(less.copy(maxBitrate = Bitrate(200_000)))
        assertEquals(lessOnTheWire.copy(maxBitrateBps = 200_000), h.carrier.sends.last().presence.receiving)

        h.service.setReceiveLimit(VideoLimit.NONE)
        assertEquals(CallVideoLimit(), h.carrier.sends.last().presence.receiving)
    }

    @Test
    fun setReceiveLimit_beforeTheCall_isInTheFirstPresence() = runTest {
        val h = harness(standardRooms())
        h.service.setReceiveLimit(less)
        assertTrue(h.carrier.sends.isEmpty())

        h.service.join(textRoom)

        assertEquals(lessOnTheWire, h.carrier.sends.first().presence.receiving)
    }

    @Test
    fun setReceiveLimit_severalVideosWatched_splitsTheBitrateBetweenThoseBeingSent() = runTest {
        val rooms = standardRooms()
        rooms.upsertMember(textRoom, other, RoomMemberRole.MEMBER, RoomMemberStatus.ACTIVE, null)
        val h = harness(rooms)
        h.service.setReceiveLimit(VideoLimit(maxBitrate = Bitrate(200_000)))
        h.service.join(textRoom)
        suspend fun sending(account: AccountId, handle: CallHandle, device: Int, flags: CallFlags) {
            h.advanceSeconds(1)
            h.inbound(presence(account, handle, textRoom, h.clock.now(), device = device, flags = flags))
        }
        fun asked() = h.carrier.sends.last().presence.receiving?.maxBitrateBps
        sending(peer, handleA, device = 1, CallFlags(streaming = true))
        sending(other, handleB, device = 2, CallFlags())
        h.service.watch(peer, SourceKind.SCREEN)
        h.service.watch(other, SourceKind.CAMERA)
        assertEquals(200_000, asked(), "the one video sent gets it all")

        sending(other, handleB, device = 2, CallFlags(camera = true))
        assertEquals(100_000, asked(), "a camera came on")
        val told = h.carrier.sends.size
        sending(other, handleB, device = 2, CallFlags(camera = true, muted = true))
        assertEquals(told, h.carrier.sends.size, "nothing new to ask for")

        h.service.stopWatching(other, SourceKind.CAMERA)
        assertEquals(200_000, asked(), "it isn't watched any more")
    }

    private val less = VideoLimit(MediaSize(854, 480), maxFrameRate = 5)

    /** [less] as a viewer's presence asks for it. */
    private val lessOnTheWire = CallVideoLimit(MediaSize(854, 480), maxFrameRate = 5)

    /** [account] is in the call on [device], watching our camera and screen and taking at most [receiving] of each. */
    private suspend fun watchedBy(
        h: CallHarness,
        account: AccountId,
        handle: CallHandle,
        device: Int,
        receiving: CallVideoLimit = CallVideoLimit(),
    ) = h.inbound(
        presence(
            account,
            handle,
            textRoom,
            h.clock.now(),
            device = device,
            watching = listOf(CallWatch(local, setOf(WatchedSource.CAMERA, WatchedSource.SCREEN))),
            receiving = receiving,
        ),
    )

    @Test
    fun publish_camera_noWatchers_isNotRouted() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        val camera = h.openSource()

        h.service.publish(SourceKind.CAMERA, camera)
        h.settle()

        assertFalse(camera in h.carrier.lastRoutes)
        assertEquals(setOf(handleA), h.carrier.lastRoutes[mic])
    }

    @Test
    fun unpublish_camera_closesItClearsFlagAndRoute() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(
            presence(peer, handleA, textRoom, h.clock.now(), device = 1, watching = listOf(CallWatch(local, setOf(WatchedSource.CAMERA)))),
        )
        val camera = h.openSource()
        h.service.publish(SourceKind.CAMERA, camera)
        h.settle()
        assertEquals(setOf(handleA), h.carrier.lastRoutes[camera])

        h.service.unpublish(SourceKind.CAMERA)
        h.settle()

        assertEquals(listOf(camera), h.media.closedSources)
        assertEquals(emptyMap(), h.service.current.value?.self?.published)
        assertFalse(h.carrier.sends.last().presence.flags.camera)
        assertFalse(camera in h.carrier.lastRoutes)
    }

    @Test
    fun endedSource_publishedScreen_isUnpublishedWithItsSound() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val screen = h.openSource()
        val sound = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        h.service.publish(SourceKind.SCREEN_AUDIO, sound)
        h.settle()

        h.media.endedSources.emit(screen)
        h.settle()

        assertEquals(emptyMap(), h.service.current.value?.self?.published)
        assertTrue(sound in h.media.closedSources)
        assertFalse(h.carrier.sends.last().presence.flags.streaming)
    }

    @Test
    fun endedSource_replacedMeanwhile_leavesTheNewerOne() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val first = h.openSource()
        val second = h.openSource()
        h.service.publish(SourceKind.SCREEN, first)
        h.service.publish(SourceKind.SCREEN, second)
        h.settle()

        h.media.endedSources.emit(first)
        h.settle()

        assertEquals(mapOf(SourceKind.SCREEN to second), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_screenAudioWithoutScreen_refusedNoScreen() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val audio = h.openSource()

        val result = h.service.publish(SourceKind.SCREEN_AUDIO, audio)
        h.settle()

        assertEquals(Outcome.Refused(PublishRefusal.NO_SCREEN), result)
        assertEquals(emptyMap(), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_screenAudio_routesOnlyToDevicesWatchingTheScreen() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(
            presence(
                peer,
                handleA,
                textRoom,
                h.clock.now(),
                device = 1,
                watching = listOf(CallWatch(local, setOf(WatchedSource.SCREEN)))
            ),
        )
        h.inbound(
            presence(
                peer,
                handleB,
                textRoom,
                h.clock.now(),
                device = 2,
                watching = listOf(CallWatch(local, setOf(WatchedSource.CAMERA)))
            ),
        )
        val screen = h.openSource()
        val audio = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)

        val result = h.service.publish(SourceKind.SCREEN_AUDIO, audio)
        h.settle()

        assertEquals(Outcome.Published, result)
        assertEquals(setOf(handleA), h.carrier.lastRoutes[audio])
        assertEquals(CallFlags(streaming = true), h.carrier.sends.last().presence.flags)
    }

    @Test
    fun unpublish_screen_closesItsAudioToo() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val screen = h.openSource()
        val audio = h.openSource()
        h.service.publish(SourceKind.SCREEN, screen)
        h.service.publish(SourceKind.SCREEN_AUDIO, audio)

        h.service.unpublish(SourceKind.SCREEN)
        h.settle()

        assertEquals(setOf(screen, audio), h.media.closedSources.toSet())
        assertEquals(emptyMap(), h.service.current.value?.self?.published)
    }

    @Test
    fun publish_newScreen_closesTheOldScreensAudio() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val first = h.openSource()
        val audio = h.openSource()
        h.service.publish(SourceKind.SCREEN, first)
        h.service.publish(SourceKind.SCREEN_AUDIO, audio)
        val second = h.openSource()

        h.service.publish(SourceKind.SCREEN, second)
        h.settle()

        assertEquals(setOf(first, audio), h.media.closedSources.toSet())
        assertEquals(mapOf(SourceKind.SCREEN to second), h.service.current.value?.self?.published)
    }

    @Test
    fun watch_screenAudio_throwsIllegalArgument() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        assertFailsWith<IllegalArgumentException> { h.service.watch(peer, SourceKind.SCREEN_AUDIO) }
    }

    @Test
    fun leave_withPublishedCamera_closesIt() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val camera = h.openSource()
        h.service.publish(SourceKind.CAMERA, camera)

        h.service.leave()
        h.settle()

        assertTrue(camera in h.media.closedSources)
        assertNull(h.service.current.value)
    }

    @Test
    fun watch_account_addsItToSentPresenceAndSelfState() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)

        h.service.watch(peer, SourceKind.CAMERA)
        h.settle()

        assertEquals(listOf(CallWatch(peer, setOf(WatchedSource.CAMERA))), h.carrier.sends.last().presence.watching)
        assertEquals(mapOf(peer to setOf(SourceKind.CAMERA)), h.service.current.value?.self?.watching)
    }

    @Test
    fun stopWatching_lastSource_removesTheAccountFromWatching() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.service.watch(peer, SourceKind.CAMERA)

        h.service.stopWatching(peer, SourceKind.CAMERA)
        h.settle()

        assertEquals(emptyList(), h.carrier.sends.last().presence.watching)
        assertEquals(emptyMap(), h.service.current.value?.self?.watching)
    }

    @Test
    fun watch_notInCall_isIgnored() = runTest {
        val h = harness(standardRooms())

        h.service.watch(peer, SourceKind.CAMERA)
        h.settle()

        assertTrue(h.carrier.sends.isEmpty())
        assertNull(h.service.current.value)
    }

    @Test
    fun cameraStream_watched_isSwitchedOn() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        h.service.watch(peer, SourceKind.CAMERA)
        val stream = RemoteStreamId(Uuid.random())

        h.setStreams(handleA to mapOf(stream to SourceKind.CAMERA))

        assertEquals(true, h.media.enabledByStream[stream])
    }

    @Test
    fun cameraStream_watchStopped_isSwitchedOff() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        h.inbound(presence(peer, handleA, textRoom, h.clock.now(), device = 1))
        h.service.watch(peer, SourceKind.CAMERA)
        val stream = RemoteStreamId(Uuid.random())
        h.setStreams(handleA to mapOf(stream to SourceKind.CAMERA))
        assertEquals(true, h.media.enabledByStream[stream])

        h.service.stopWatching(peer, SourceKind.CAMERA)
        h.settle()

        assertEquals(false, h.media.enabledByStream[stream])
    }

    @Test
    fun publish_mic_throwsIllegalArgument() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = LocalSourceId(Uuid.random())

        assertFailsWith<IllegalArgumentException> { h.service.publish(SourceKind.MIC, mic) }
    }

    @Test
    fun publish_theCallsMicrophoneAsCamera_throwsIllegalArgument() = runTest {
        val h = harness(standardRooms())
        h.service.join(textRoom)
        val mic = h.media.openedMics.single()

        assertFailsWith<IllegalArgumentException> { h.service.publish(SourceKind.CAMERA, mic) }
        assertEquals(emptyList(), h.media.closedSources)
    }

    @Test
    fun presence_olderThanOneAlreadyApplied_isDropped() = runTest {
        val h = harness(standardRooms())
        val now = h.clock.now()
        // The newer presence (unmuted) came over WebRTC; the older one (muted) arrives late over Tor.
        h.inbound(presence(peer, handleA, textRoom, now, flags = CallFlags(muted = false), sentAt = now))
        h.inbound(presence(peer, handleA, textRoom, now, flags = CallFlags(muted = true), sentAt = now - 1.seconds))

        assertEquals(false, h.service.calls.value[textRoom]?.participants?.single()?.muted)
    }

    @Test
    fun presence_olderByMoreThanItLives_isAppliedAsAClockChange() = runTest {
        val h = harness(standardRooms())
        val now = h.clock.now()
        // The sender's clock went back an hour: its next presence is far older than the last, not overtaken.
        h.inbound(
            presence(
                peer,
                handleA,
                textRoom,
                now,
                flags = CallFlags(muted = false),
                sentAt = now
            )
        )
        h.inbound(
            presence(
                peer,
                handleA,
                textRoom,
                now,
                flags = CallFlags(muted = true),
                sentAt = now - 1.hours
            )
        )

        assertEquals(true, h.service.calls.value[textRoom]?.participants?.single()?.muted)
    }
}
