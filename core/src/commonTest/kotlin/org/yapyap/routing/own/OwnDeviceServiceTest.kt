package org.yapyap.routing.own

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.MAX_DECLINED_CALLS
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.push.DESKTOP_DEVICE
import org.yapyap.routing.push.OWN_DESKTOP_DEVICE
import org.yapyap.routing.push.OWN_PHONE_DEVICE
import org.yapyap.routing.push.PHONE_DEVICE
import org.yapyap.routing.push.PushTestWorld
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.testfixtures.RecordingPushWakes
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.transport.webrtc.types.WebRtcSessionPhase
import org.yapyap.transport.webrtc.types.WebRtcSessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** What the account's devices tell each other over their links (docs/mobile/push-notifications.md §5.2). */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnDeviceServiceTest {
    private val room = RoomId(Uuid.random())
    private val world = PushTestWorld().also {
        it.identity.deviceTypes[OWN_DESKTOP_DEVICE] = DeviceType.DESKTOP
        it.identity.deviceTypes[OWN_PHONE_DEVICE] = DeviceType.ANDROID
        it.identity.deviceTypes[DESKTOP_DEVICE] = DeviceType.DESKTOP
    }
    private val service = OwnDeviceService(
        world.ctx,
        SystemSender(
            world.ctx,
            LinkPreferencePolicy(world.ctx.routerConfig),
            EnvelopeDispatcher(world.ctx),
            InMemoryPacketDeduplicator(),
        ),
        RecordingPushWakes(),
    )

    private val grace = world.config.ownDeviceGrace

    private fun closeLink(peer: PeerId) {
        world.webRtc.simulateEnvelopeChannelClosed(peer)
        world.webRtc.setSessionState(WebRtcSessionState(peer, WebRtcSessionPhase.CLOSED))
    }

    private fun TestScope.start() {
        service.runIn(backgroundScope)
        runCurrent()
    }

    /** Every state sent, with whom it went to, in order. */
    private fun sent(): List<Pair<PeerId, SystemPayload>> =
        world.webRtc.sendEnvelopeCalls.map { it.first to SystemPayload.decode(it.second.routingHeader) }

    private fun state(active: Boolean, declined: RoomId? = null) =
        SystemPayload.OwnDeviceState(active, setOfNotNull(declined))

    private suspend fun hear(from: PeerId, state: SystemPayload.OwnDeviceState, at: Long = 100) =
        service.onOwnDeviceState(from, state, epochSeconds(at))

    @Test
    fun setActive_change_goesToLinkedOwnDevicesOnly() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        world.openLink(PHONE_DEVICE)
        start()

        service.setActive(true)
        runCurrent()
        service.setActive(false)
        runCurrent()

        assertEquals(
            listOf<Pair<PeerId, SystemPayload>>(OWN_DESKTOP_DEVICE to state(true), OWN_DESKTOP_DEVICE to state(false)),
            sent(),
        )
    }

    @Test
    fun linkUp_ownDevice_isToldTheStateNow() = runTest {
        start()
        service.setActive(true)
        service.setDeclined(setOf(room))
        runCurrent()
        assertTrue(sent().isEmpty())

        world.openLink(PHONE_DEVICE)
        world.openLink(OWN_PHONE_DEVICE)
        runCurrent()

        assertEquals(listOf<Pair<PeerId, SystemPayload>>(OWN_PHONE_DEVICE to state(true, room)), sent())
    }

    @Test
    fun setDeclined_nothingDeclinedAndNoActivityKnown_saysNothing() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        service.setDeclined(emptySet())
        runCurrent()
        assertTrue(sent().isEmpty())
    }

    @Test
    fun setDeclined_moreThanAPacketHolds_sendsAsManyAsFit() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        service.setDeclined(List(MAX_DECLINED_CALLS + 1) { RoomId(Uuid.random()) }.toSet())
        runCurrent()
        assertEquals(MAX_DECLINED_CALLS, (sent().single().second as SystemPayload.OwnDeviceState).declinedCalls.size)
    }

    @Test
    fun state_fromAnotherAccount_isIgnored() = runTest {
        start()
        hear(DESKTOP_DEVICE, state(true, room))
        assertFalse(service.activeElsewhere.value)
        assertTrue(service.declinedElsewhere.value.isEmpty())
    }

    @Test
    fun state_activePhone_doesNotCountAsActive_butItsDeclinesDo() = runTest {
        start()
        hear(OWN_PHONE_DEVICE, state(true, room))
        assertFalse(service.activeElsewhere.value)
        assertEquals(setOf(room), service.declinedElsewhere.value)
    }

    @Test
    fun state_olderThanTheLastOne_isIgnored() = runTest {
        start()
        hear(OWN_DESKTOP_DEVICE, state(false), at = 200)
        hear(OWN_DESKTOP_DEVICE, state(true), at = 100)
        assertFalse(service.activeElsewhere.value)
    }

    @Test
    fun linkDown_activeDesktop_countsAsActiveForTheGraceOnly() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true))

        closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace - 1.milliseconds)
        assertTrue(service.activeElsewhere.value)
        advanceTimeBy(2.milliseconds)

        assertFalse(service.activeElsewhere.value)
    }

    @Test
    fun linkDown_backWithinTheGrace_staysActive() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true))

        closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace / 2)
        world.openLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace)

        assertTrue(service.activeElsewhere.value)
    }

    @Test
    fun state_handledAfterItsLinkClosed_isForgottenToo() = runTest {
        start()
        hear(OWN_DESKTOP_DEVICE, state(true))
        assertTrue(service.activeElsewhere.value)
        advanceTimeBy(grace + 1.milliseconds)
        assertFalse(service.activeElsewhere.value)
    }

    @Test
    fun state_olderByAClockSetBack_countsOnceTheLastOneIsNoLongerFresh() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true), at = 4_000)
        world.clock.advanceBy(world.config.ownDeviceReorderSpan)
        hear(OWN_DESKTOP_DEVICE, state(false), at = 400)
        assertFalse(service.activeElsewhere.value)
    }

    @Test
    fun logOff_activeDesktop_noLongerCountsAsActive_butItsDeclineHoldsWhileTheCallMayRing() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true, room))
        service.onOwnDeviceLogOff(OWN_DESKTOP_DEVICE, epochSeconds(101))
        closeLink(OWN_DESKTOP_DEVICE)
        assertFalse(service.activeElsewhere.value)
        assertEquals(setOf(room), service.declinedElsewhere.value)
        advanceTimeBy(world.config.ownDeviceDeclinesKept - 1.milliseconds)
        assertEquals(setOf(room), service.declinedElsewhere.value)
        advanceTimeBy(2.milliseconds)
        assertTrue(service.declinedElsewhere.value.isEmpty())
    }

    @Test
    fun setActive_sendFails_isSentAgain() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        world.webRtc.sendEnvelopeFailure = IllegalStateException("link broke")
        service.setActive(true)
        runCurrent()
        service.setActive(false)
        runCurrent()

        assertEquals(state(false), sent().last().second)
        assertEquals(2, sent().size, "the state that failed is not sent once it is out of date")
    }

    @Test
    fun setActive_oneDevicesLinkIsStuck_theOthersAreToldAtOnce() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        world.openLink(OWN_PHONE_DEVICE)
        start()
        var first = true
        world.webRtc.beforeSend = {
            if (first) {
                first = false
                awaitCancellation()
            }
        }
        service.setActive(true)
        runCurrent()
        assertEquals(1, sent().size)
    }

    @Test
    fun linkDown_anotherLinkStays_isToldAgain_andStaysActive() = runTest {
        world.torByPeer[OWN_DESKTOP_DEVICE] = TorEndpoint("owndesktop.onion", 80)
        world.ctx.torPeers.openSession(OWN_DESKTOP_DEVICE)
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        service.setActive(true)
        hear(OWN_DESKTOP_DEVICE, state(true))
        runCurrent()

        closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace + 1.milliseconds)

        val overTor = world.tor.sends.map { SystemPayload.decode(it.second.routingHeader) }
        assertEquals(listOf<SystemPayload>(state(true)), overTor)
        assertTrue(service.activeElsewhere.value)
    }

    @Test
    fun setActive_sendFails_andNothingChanges_isSentAgainAfterTheRetryDelay() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        world.webRtc.sendEnvelopeFailure = IllegalStateException("link broke")
        service.setActive(true)
        runCurrent()
        assertEquals(1, sent().size)
        advanceTimeBy(world.config.ownDeviceRetryDelay + 1.milliseconds)
        assertEquals(listOf<SystemPayload>(state(true), state(true)), sent().map { it.second })
    }

    @Test
    fun stopTelling_aLinkClosesAfterwards_saysNothingMore() = runTest {
        world.torByPeer[OWN_DESKTOP_DEVICE] = TorEndpoint("owndesktop.onion", 80)
        world.ctx.torPeers.openSession(OWN_DESKTOP_DEVICE)
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        service.setActive(true)
        runCurrent()

        service.stopTelling()
        closeLink(OWN_DESKTOP_DEVICE)
        runCurrent()

        assertTrue(world.tor.sends.isEmpty())
    }

    @Test
    fun logOff_stateSentBeforeItComesLater_doesNotCount() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true), at = 100)
        service.onOwnDeviceLogOff(OWN_DESKTOP_DEVICE, epochSeconds(102))
        hear(OWN_DESKTOP_DEVICE, state(true), at = 101)
        assertFalse(service.activeElsewhere.value)
    }

    @Test
    fun linkDown_twiceInTheGrace_countsFromTheLastOne() = runTest {
        world.openLink(OWN_DESKTOP_DEVICE)
        start()
        hear(OWN_DESKTOP_DEVICE, state(true))
        closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace - 5.seconds)
        world.openLink(OWN_DESKTOP_DEVICE)
        runCurrent()
        closeLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(grace - 1.milliseconds)
        assertTrue(service.activeElsewhere.value)
        advanceTimeBy(2.milliseconds)
        assertFalse(service.activeElsewhere.value)
    }
}
