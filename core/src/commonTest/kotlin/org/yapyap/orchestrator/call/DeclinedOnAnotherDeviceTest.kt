package org.yapyap.orchestrator.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.runtime.call.DefaultCallService
import org.yapyap.orchestrator.runtime.call.LocalCallState
import org.yapyap.orchestrator.space.SpaceViewReader
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.CallFlags
import org.yapyap.protocol.envelopes.CallPresenceState
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.own.OwnDeviceService
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.push.OWN_DESKTOP_DEVICE
import org.yapyap.routing.push.PushTestWorld
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.CallInbound
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.testfixtures.FakeLocalIdentity
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.FakeSpaceRepository
import org.yapyap.testfixtures.NoopRoomEventProjector
import org.yapyap.testfixtures.RecordingPushWakes
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** A phone whose user declines a call on their PC, from the PC's packet to the ringing (walkthrough 8 of the push design). */
@OptIn(ExperimentalCoroutinesApi::class)
class DeclinedOnAnotherDeviceTest {
    private val caller = AccountId("caller")
    private val phone = AccountId("push-local-account")
    private val room = RoomId(Uuid.random())
    private val world = PushTestWorld().also { it.identity.deviceTypes[OWN_DESKTOP_DEVICE] = DeviceType.DESKTOP }
    private val carrier = RecordingCallCarrier()
    private val ownDevices = OwnDeviceService(
        world.ctx,
        SystemSender(
            world.ctx,
            LinkPreferencePolicy(world.ctx.routerConfig),
            EnvelopeDispatcher(world.ctx),
            InMemoryPacketDeduplicator(),
        ),
        RecordingPushWakes(),
    )

    private suspend fun TestScope.startCalls(): DefaultCallService {
        val rooms = FakeRoomRepository(members = mapOf(room to listOf(phone, caller)))
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "text")
        val config = MutableStateFlow(OrchestratorConfig())
        val calls = DefaultCallService(
            callCarrier = carrier,
            ownDevices = ownDevices,
            media = RecordingCallMedia(),
            log = RecordingCallLog(),
            localCallState = LocalCallState(rooms, world.clock, config),
            roomRepository = rooms,
            roomChanges = MutableSharedFlow(),
            localIdentity = FakeLocalIdentity(phone),
            config = config,
            clock = world.clock,
            spaceViews = SpaceViewReader(rooms, FakeSpaceRepository(), DefaultCryptoProvider()),
            roomEvents = NoopRoomEventProjector(),
        )
        world.openLink(OWN_DESKTOP_DEVICE)
        ownDevices.runIn(backgroundScope)
        calls.start(backgroundScope)
        runCurrent()
        return calls
    }

    private suspend fun TestScope.pcDeclined(rooms: Set<RoomId>) {
        ownDevices.onOwnDeviceState(OWN_DESKTOP_DEVICE, SystemPayload.OwnDeviceState(true, rooms), world.clock.now())
        runCurrent()
    }

    /** The phone hears that [caller] has been in the call for [joinedAgo]. */
    private suspend fun TestScope.hearCall(joinedAgo: Duration) {
        val now = world.clock.now()
        carrier.emit(
            CallInbound.Presence(
                account = caller,
                handle = CallHandle(Uuid.random()),
                device = deviceIdOf(1),
                presence = SystemPayload.CallPresence(
                    roomId = room,
                    state = CallPresenceState.JOINED,
                    joinedAgoMillis = joinedAgo.inWholeMilliseconds,
                    flags = CallFlags(),
                    watching = emptyList(),
                    intervalMillis = 15_000,
                    sentAt = now,
                ),
                receivedAt = now,
            ),
        )
        runCurrent()
    }

    private fun TestScope.pass(time: Duration) {
        world.clock.advanceBy(time)
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun call_declinedOnThePcBeforeThePhoneHearsOfIt_neverRings() = runTest {
        val calls = startCalls()
        pcDeclined(setOf(room))
        hearCall(joinedAgo = 5.seconds)
        assertTrue(calls.ringing.value.isEmpty())
    }

    @Test
    fun call_ringingWhenThePcDeclines_stopsRinging() = runTest {
        val calls = startCalls()
        hearCall(joinedAgo = 1.seconds)
        assertEquals(setOf(room), calls.ringing.value)
        pcDeclined(setOf(room))
        assertTrue(calls.ringing.value.isEmpty())
    }

    @Test
    fun call_declinedOnAPcThatQuitsAtOnce_doesNotRingEither() = runTest {
        val calls = startCalls()
        pcDeclined(setOf(room))
        ownDevices.onOwnDeviceLogOff(OWN_DESKTOP_DEVICE, world.clock.now())
        world.webRtc.simulateEnvelopeChannelClosed(OWN_DESKTOP_DEVICE)
        world.webRtc.setSessionState(WebRtcSessionState(OWN_DESKTOP_DEVICE, WebRtcSessionPhase.CLOSED))
        pass(world.config.ownDeviceGrace + 2.seconds)
        hearCall(joinedAgo = 35.seconds)
        assertTrue(calls.ringing.value.isEmpty())
    }
}
