package org.yapyap.orchestrator.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.RoomType
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.own.OwnDeviceService
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.push.OWN_DESKTOP_DEVICE
import org.yapyap.routing.push.PushTestWorld
import org.yapyap.routing.router.CallHandle
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.testfixtures.FakeRoomRepository
import org.yapyap.testfixtures.virtualClock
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
    private val account = AccountId("push-local-account")
    private val room = RoomId(Uuid.random())
    /** The phone with its link to the PC up, both its own-device service and its calls started. */
    private inner class Phone(scope: TestScope) {
        val clock = scope.virtualClock()
        val world = PushTestWorld(time = clock).also { it.identity.deviceTypes[OWN_DESKTOP_DEVICE] = DeviceType.DESKTOP }
        val ownDevices = OwnDeviceService(
            world.ctx,
            SystemSender(
                world.ctx,
                LinkPreferencePolicy(world.ctx.routerConfig),
                EnvelopeDispatcher(world.ctx),
                InMemoryPacketDeduplicator(),
            ),
        ).also {
            world.openLink(OWN_DESKTOP_DEVICE)
            it.runIn(scope.backgroundScope)
        }
    }

    private suspend fun TestScope.startCalls(phone: Phone): CallHarness {
        val rooms = FakeRoomRepository(members = mapOf(room to listOf(account, caller)))
        rooms.ensureRoomExists(room, RoomType.TEXT_CHANNEL, "text")
        return CallHarness(this, account, rooms, clock = phone.clock, otherDevices = phone.ownDevices)
    }

    private suspend fun TestScope.pcDeclined(phone: Phone, rooms: Set<RoomId>) {
        phone.ownDevices.onOwnDeviceState(
            OWN_DESKTOP_DEVICE,
            SystemPayload.OwnDeviceState(true, rooms),
            phone.clock.now(),
        )
        runCurrent()
    }

    /** The phone hears that [caller] has been in the call for [joinedAgo]. */
    private suspend fun CallHarness.hearCall(joinedAgo: Duration) = inbound(
        presence(
            caller,
            CallHandle(Uuid.random()),
            room,
            clock.now(),
            joinedAgoMillis = joinedAgo.inWholeMilliseconds,
        ),
    )

    @Test
    fun call_declinedOnThePcBeforeThePhoneHearsOfIt_neverRings() = runTest {
        val phone = Phone(this)
        val calls = startCalls(phone)
        pcDeclined(phone, setOf(room))
        calls.hearCall(joinedAgo = 5.seconds)
        assertTrue(calls.service.ringing.value.isEmpty())
    }

    @Test
    fun call_ringingWhenThePcDeclines_stopsRinging() = runTest {
        val phone = Phone(this)
        val calls = startCalls(phone)
        calls.hearCall(joinedAgo = 1.seconds)
        assertEquals(setOf(room), calls.service.ringing.value)
        pcDeclined(phone, setOf(room))
        assertTrue(calls.service.ringing.value.isEmpty())
    }

    @Test
    fun call_declinedOnAPcThatQuitsAtOnce_doesNotRingEither() = runTest {
        val phone = Phone(this)
        val calls = startCalls(phone)
        pcDeclined(phone, setOf(room))
        phone.ownDevices.onOwnDeviceLogOff(OWN_DESKTOP_DEVICE, phone.clock.now())
        phone.world.closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(phone.world.config.ownDeviceGrace + 2.seconds)
        calls.hearCall(joinedAgo = 35.seconds)
        assertTrue(calls.service.ringing.value.isEmpty())
    }
}
