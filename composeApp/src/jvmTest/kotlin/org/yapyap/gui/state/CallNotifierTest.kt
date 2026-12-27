package org.yapyap.gui.state

import kotlin.test.assertNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.yapyap.gui.prefs.RingHere
import org.yapyap.gui.session.ActiveCall
import org.yapyap.gui.session.CallSink
import org.yapyap.gui.session.RingSound
import org.yapyap.gui.session.RingingCall
import org.yapyap.orchestrator.runtime.call.CallParticipant
import org.yapyap.orchestrator.runtime.call.CurrentCall
import org.yapyap.orchestrator.runtime.call.RingOut
import org.yapyap.orchestrator.runtime.call.RoomCall
import org.yapyap.orchestrator.runtime.call.SelfCallState
import org.yapyap.orchestrator.runtime.identity.AccountAvailability
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.DeviceView
import org.yapyap.orchestrator.runtime.room.RoomDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class CallNotifierTest {
    private val me = AccountId("me")
    private val alice = AccountId("alice")
    private val room = RoomDetails(
        RoomId(Uuid.random()),
        "Lounge",
        RoomType.VOICE_CHANNEL,
        spaceId = null,
        archived = false,
        members = emptyList(),
        accessBits = emptySet(),
        hasNewerContent = false,
        directAccount = null,
        ownContent = false,
        othersContent = false,
        ownStart = false,
    )

    private fun listed(details: RoomDetails, placement: RoomPlacement) = RoomListItem(
        details = details,
        preview = null,
        pinned = false,
        muted = false,
        hidden = false,
        unread = false,
        mentions = 0,
        title = details.name,
        placement = placement,
    )

    private val placement = MutableStateFlow(RoomPlacement.MAIN)
    private val ringing = MutableStateFlow<Set<RoomId>>(emptySet())
    private val live = MutableStateFlow<Map<RoomId, RoomCall>>(emptyMap())
    private val current = MutableStateFlow<CurrentCall?>(null)
    private val answered = MutableStateFlow<RoomId?>(null)
    private val focused = MutableStateFlow(false)
    private val ringsHere = MutableStateFlow(true)
    private val sounds = MutableStateFlow(true)
    private val sink = RecordingCallSink()

    /** What the app itself plays now, and the last thing it was told to. */
    private val ringer = MutableStateFlow<RingSound?>(null)
    private val dialing = MutableStateFlow(false)

    private sealed interface Seen {
        data class Ring(val call: RingingCall?) : Seen

        data class InCall(val call: ActiveCall?) : Seen
    }

    private class RecordingCallSink : CallSink {
        val rings = Channel<Seen.Ring>(Channel.UNLIMITED)
        val calls = Channel<Seen.InCall>(Channel.UNLIMITED)

        /** As Android's does; a desktop's leaves the sound to the app. */
        override var ringsAloud = true

        override suspend fun ring(call: RingingCall?) {
            rings.trySend(Seen.Ring(call))
        }

        override fun inCall(call: ActiveCall?) {
            calls.trySend(Seen.InCall(call))
        }
    }

    /** Titles are read from resources off the test dispatcher, so these wait in real time. */
    private suspend fun nextRing(): RingingCall? =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { sink.rings.receive() } }.call

    private suspend fun nextCall(): ActiveCall? =
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { sink.calls.receive() } }.call

    private val localDevice = DeviceView(
        deviceId = PeerId("mine"),
        torEndpoint = null,
        deviceType = DeviceType.entries.first(),
        status = IdentityStatus.ACTIVE,
        isLocal = true,
        provisional = false,
        offeredIceServerUrls = emptyList(),
    )

    private fun currentCall(ringOut: RingOut? = null, roomId: RoomId = room.roomId) =
        CurrentCall(roomId, SelfCallState(false, false, true, emptyMap(), emptyMap(), true), emptyList(), ringOut)

    private fun account(id: AccountId, name: String) = AccountView(
        accountId = id,
        displayName = name,
        role = AccountRole.MEMBER,
        status = IdentityStatus.ACTIVE,
        isLocal = id == me,
        availability = AccountAvailability(AvailabilityLabel.entries.first(), null),
        devices = if (id == me) listOf(localDevice) else emptyList(),
    )

    private fun TestScope.start(): CoroutineScope {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val accounts = listOf(account(me, "Me"), account(alice, "Alice"))
        CallNotifier(
            scope = scope,
            ringing = ringing,
            answered = answered,
            live = live,
            current = current,
            accounts = MutableStateFlow(accounts),
            rooms = MutableStateFlow(listOf(listed(room, placement.value))),
            windowFocused = focused,
            ringsHere = ringsHere,
            sounds = sounds,
            sink = sink,
            ringer = { ringer.value = it },
            dial = { dialing.value = it },
        ).start()
        return scope
    }

    private fun ringFromAlice() {
        val participant = CallParticipant(
            account = alice,
            joinedAt = Instant.fromEpochMilliseconds(0),
            muted = false,
            deafened = false,
            camera = false,
            streaming = false,
            watchers = emptyMap(),
        )
        live.value = mapOf(room.roomId to RoomCall(room.roomId, listOf(participant), Instant.fromEpochMilliseconds(0)))
        ringing.value = setOf(room.roomId)
    }

    @Test
    fun ring_windowNotFocused_ringsWithCallerAndRoom() = runTest {
        start()
        assertEquals(null, nextRing())
        ringFromAlice()
        assertEquals(RingingCall(room.roomId, "Lounge", "Alice"), nextRing())
        ringing.value = emptySet()
        assertEquals(null, nextRing())
    }

    @Test
    fun ring_callEndsBeforeItStopsRinging_isNotShownAgainWithoutACaller() = runTest {
        start()
        assertEquals(null, nextRing())
        ringFromAlice()
        assertEquals(RingingCall(room.roomId, "Lounge", "Alice"), nextRing())
        live.value = emptyMap()
        assertEquals(null, nextRing())
    }

    @Test
    fun ring_roomOffMain_neverRings() = runTest {
        placement.value = RoomPlacement.OTHERS
        start()
        assertEquals(null, nextRing())
        ringFromAlice()
        // The call changes nothing the sink shows: it stays at "not ringing".
        assertEquals(null, withContext(Dispatchers.Default) { withTimeoutOrNull(500.milliseconds) { sink.rings.receive() } })
    }

    @Test
    fun ring_windowFocused_leavesItToTheInAppDialogUntilTheWindowLeaves() = runTest {
        focused.value = true
        ringFromAlice()
        start()
        assertEquals(null, nextRing())
        focused.value = false
        assertEquals(RingingCall(room.roomId, "Lounge", "Alice"), nextRing())
        focused.value = true
        assertEquals(null, nextRing())
    }

    @Test
    fun ring_doesNotRingHere_staysQuietUntilItDoes() = runTest {
        ringsHere.value = false
        ringFromAlice()
        start()
        assertEquals(null, nextRing())
        ringsHere.value = true
        assertEquals(RingingCall(room.roomId, "Lounge", "Alice"), nextRing())
    }

    @Test
    fun ringer_appOpen_ringsUntilTheCallStops() = runTest {
        focused.value = true
        start()
        ringFromAlice()
        runCurrent()
        assertEquals(RingSound.RINGTONE, ringer.value)
        ringing.value = emptySet()
        runCurrent()
        assertNull(ringer.value)
    }

    @Test
    fun ringer_appNotOnScreen_leavesTheSoundToASinkThatRingsAloud() = runTest {
        start()
        ringFromAlice()
        runCurrent()
        assertNull(ringer.value)

        focused.value = true
        runCurrent()
        assertEquals(RingSound.RINGTONE, ringer.value)
    }

    @Test
    fun ringer_windowNotFocused_ringsBesideASilentSink() = runTest {
        sink.ringsAloud = false
        start()
        ringFromAlice()
        runCurrent()
        assertEquals(RingSound.RINGTONE, ringer.value)
    }

    @Test
    fun ringer_answeredInTheNotification_staysSilentAsTheAppOpens() = runTest {
        start()
        ringFromAlice()
        runCurrent()
        answered.value = room.roomId
        focused.value = true
        runCurrent()
        assertNull(ringer.value)

        // Refused: it rings on.
        answered.value = null
        runCurrent()
        assertEquals(RingSound.RINGTONE, ringer.value)
    }

    @Test
    fun ringer_answered_isSilentBeforeTheRingingEnds() = runTest {
        focused.value = true
        start()
        ringFromAlice()
        runCurrent()
        current.value = currentCall()
        runCurrent()
        assertNull(ringer.value)
    }

    @Test
    fun ringer_duringAnotherCall_playsCallWaiting() = runTest {
        focused.value = true
        current.value = currentCall(roomId = RoomId(Uuid.random()))
        start()
        ringFromAlice()
        runCurrent()
        assertEquals(RingSound.CALL_WAITING, ringer.value)
    }

    @Test
    fun ringer_soundsOffOrNotRingingHere_staysSilent() = runTest {
        focused.value = true
        sounds.value = false
        start()
        ringFromAlice()
        runCurrent()
        assertNull(ringer.value)

        ringsHere.value = false
        sounds.value = true
        runCurrent()
        assertNull(ringer.value)
    }

    @Test
    fun ringer_nodeStopsWhileRinging_stops() = runTest {
        focused.value = true
        val scope = start()
        ringFromAlice()
        runCurrent()
        scope.cancel()
        runCurrent()
        assertNull(ringer.value)
    }

    @Test
    fun dialingTone_soundsOnlyWhileItRingsAtTheOtherEnd() = runTest {
        start()
        val heard = listOf(RingOut.CONNECTING, RingOut.RINGING, RingOut.UNANSWERED, null).map { ringOut ->
            current.value = currentCall(ringOut)
            runCurrent()
            dialing.value
        }
        assertEquals(listOf(false, true, false, false), heard)
    }

    @Test
    fun dialingTone_callLeftWhileRinging_stops() = runTest {
        start()
        current.value = currentCall(RingOut.RINGING)
        runCurrent()
        current.value = null
        runCurrent()
        assertFalse(dialing.value)
    }

    @Test
    fun callsRingHere_onlyUnlessActiveElsewhereDependsOnWhereTheUserIs() = runTest {
        suspend fun rings(ringHere: RingHere, here: Boolean, elsewhere: Boolean) =
            callsRingHere(flowOf(ringHere), flowOf(here), flowOf(elsewhere)).first()

        assertTrue(rings(RingHere.ALWAYS, here = false, elsewhere = true))
        assertFalse(rings(RingHere.UNLESS_ACTIVE_ELSEWHERE, here = false, elsewhere = true))
        assertTrue(rings(RingHere.UNLESS_ACTIVE_ELSEWHERE, here = true, elsewhere = true))
        assertTrue(rings(RingHere.UNLESS_ACTIVE_ELSEWHERE, here = false, elsewhere = false))
    }

    @Test
    fun inCall_currentCall_reportsTheRoomUntilItEnds() = runTest {
        start()
        assertEquals(null, nextCall())
        current.value = currentCall()
        assertEquals(ActiveCall(room.roomId, "Lounge"), nextCall())
        current.value = null
        assertEquals(null, nextCall())
    }

    @Test
    fun stop_duringRingingCall_clearsRingingAndCall() = runTest {
        ringFromAlice()
        current.value = currentCall()
        val scope = start()
        assertEquals(RingingCall(room.roomId, "Lounge", "Alice"), nextRing())
        assertEquals(ActiveCall(room.roomId, "Lounge"), nextCall())
        scope.cancel()
        assertEquals(null, nextRing())
        assertEquals(null, nextCall())
    }
}
