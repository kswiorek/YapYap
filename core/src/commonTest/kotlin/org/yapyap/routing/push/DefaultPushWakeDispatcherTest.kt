package org.yapyap.routing.push

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.outbound.EnvelopeDispatcher
import org.yapyap.routing.outbound.SystemSender
import org.yapyap.routing.policy.LinkPreferencePolicy
import org.yapyap.routing.router.InMemoryPacketDeduplicator
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingPushGatewayService
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class DefaultPushWakeDispatcherTest {

    private class Sender(
        val world: PushTestWorld,
        val webPush: RecordingWebPushClient,
        val localGateway: RecordingPushGatewayService,
        val dispatcher: DefaultPushWakeDispatcher,
    ) {
        /** The push wakes sent over Tor, with the device each went to. */
        val torWakes: List<Pair<PeerId, SystemPayload.PushWake>>
            get() = world.tor.sends.map { (_, envelope) ->
                envelope.target to SystemPayload.decode(envelope.routingHeader) as SystemPayload.PushWake
            }
    }

    private fun TestScope.sender(
        deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
        webPush: RecordingWebPushClient = RecordingWebPushClient(),
    ): Sender {
        val world = PushTestWorld(deviceStatuses)
        val systemSender = SystemSender(
            world.ctx,
            LinkPreferencePolicy(world.ctx.routerConfig),
            EnvelopeDispatcher(world.ctx),
            InMemoryPacketDeduplicator(),
        )
        val localGateway = RecordingPushGatewayService()
        val dispatcher = DefaultPushWakeDispatcher(world.ctx, systemSender, webPush, localGateway)
        dispatcher.runIn(backgroundScope)
        return Sender(world, webPush, localGateway, dispatcher)
    }

    private fun nothingSent(s: Sender): Boolean =
        s.world.tor.sends.isEmpty() && s.webPush.wakes.isEmpty() && s.localGateway.wakes.isEmpty()

    @Test
    fun wake_fcmTargetWithAnotherGateway_sendsAPushWakeToThatGateway() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(OTHER_GATEWAY_DEVICE, "token-one")

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.world.tor.sends.isNotEmpty() }

        assertEquals(
            listOf(OTHER_GATEWAY_DEVICE to SystemPayload.PushWake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)),
            s.torWakes,
        )
        assertEquals(OTHER_GATEWAY_ENDPOINT, s.world.tor.sends.single().first)
    }

    @Test
    fun wake_deviceWithAnOpenLink_sendsNothing() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(OTHER_GATEWAY_DEVICE, "token-one")
        s.world.openLink(PHONE_DEVICE)

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        runCurrent()

        assertTrue(nothingSent(s))
    }

    @Test
    fun wake_deviceWithoutPushTarget_sendsNothing() = runTest {
        val s = sender()

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        runCurrent()

        assertTrue(nothingSent(s))
    }

    @Test
    fun wake_gatewayIsNotActive_sendsNothing() = runTest {
        val s = sender(deviceStatuses = mapOf(OTHER_GATEWAY_DEVICE to IdentityStatus.BANNED))
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(OTHER_GATEWAY_DEVICE, "token-one")

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        runCurrent()

        assertTrue(nothingSent(s))
    }

    @Test
    fun wake_targetNamesThisDevice_handsTheWakeToTheLocalGateway() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(LOCAL_DEVICE, "token-one")

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.CALL)
        settleUntil { s.localGateway.wakes.isNotEmpty() }

        assertEquals(
            listOf(LOCAL_DEVICE to SystemPayload.PushWake(PHONE_DEVICE, PushWakeUrgency.CALL)),
            s.localGateway.wakes,
        )
        assertTrue(s.world.tor.sends.isEmpty())
    }

    @Test
    fun wake_targetNamesThisDevice_isForwardedByThisDevicesOwnGateway() = runTest {
        val world = PushTestWorld()
        val fcm = RecordingFcmClient()
        val webPush = RecordingWebPushClient()
        val gateway = DefaultPushGatewayService(
            world.ctx,
            fcm,
            webPush,
            FakePushGatewayCredentials(fcmSlot = serviceAccountJson().encodeToByteArray()),
        )
        val systemSender = SystemSender(
            world.ctx,
            LinkPreferencePolicy(world.ctx.routerConfig),
            EnvelopeDispatcher(world.ctx),
            InMemoryPacketDeduplicator(),
        )
        val dispatcher = DefaultPushWakeDispatcher(world.ctx, systemSender, webPush, gateway)
        gateway.runIn(backgroundScope)
        dispatcher.runIn(backgroundScope)
        world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(LOCAL_DEVICE, "token-one")

        dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { fcm.wakes.isNotEmpty() }

        assertEquals("token-one", fcm.wakes.single().target.token)
        assertTrue(world.tor.sends.isEmpty())
    }

    @Test
    fun wake_unifiedPushWithAGateway_sendsAPushWakeToThatGateway() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget(gateway = OTHER_GATEWAY_DEVICE)

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.world.tor.sends.isNotEmpty() }

        assertEquals(OTHER_GATEWAY_DEVICE, s.torWakes.single().first)
        assertTrue(s.webPush.wakes.isEmpty())
    }

    @Test
    fun wake_unifiedPushWithoutAGateway_postsToTheEndpointWithoutVapid() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget()

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.webPush.wakes.isNotEmpty() }

        val sent = s.webPush.wakes.single()
        assertEquals(unifiedPushTarget(), sent.target)
        assertEquals(PushWakeUrgency.MESSAGE, sent.urgency)
        assertEquals(s.world.config.binaryEnvelopeLifetime, sent.ttl)
        assertNull(sent.vapid)
        assertTrue(s.world.tor.sends.isEmpty())
    }

    @Test
    fun wake_endpointUnregistered_isNotPostedAgainUntilTheDevicePublishesAnother() = runTest {
        val s = sender(webPush = RecordingWebPushClient(answer = { PushSendResult.TokenUnregistered }))
        s.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget()

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.webPush.wakes.isNotEmpty() }
        s.world.clock.advanceBy(s.world.config.pushWakeMessageCoalesce)
        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        runCurrent()
        assertEquals(1, s.webPush.wakes.size)

        s.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget(endpoint = "https://push.example/up/two")
        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.webPush.wakes.size == 2 }

        assertEquals("https://push.example/up/two", s.webPush.wakes.last().target.endpointUrl)
    }

    @Test
    fun wake_burstOfMessages_sendsOneWakePerWindow() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(OTHER_GATEWAY_DEVICE, "token-one")

        repeat(5) { s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE) }
        settleUntil { s.world.tor.sends.isNotEmpty() }
        s.world.clock.advanceBy(s.world.config.pushWakeMessageCoalesce - 1.milliseconds)
        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        runCurrent()
        assertEquals(1, s.world.tor.sends.size)

        s.world.clock.advanceBy(1.milliseconds)
        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.world.tor.sends.size == 2 }
    }

    @Test
    fun wake_callWithinAMessagesWindow_stillGoes() = runTest {
        val s = sender()
        s.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(OTHER_GATEWAY_DEVICE, "token-one")

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.MESSAGE)
        settleUntil { s.world.tor.sends.isNotEmpty() }
        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.CALL)
        settleUntil { s.world.tor.sends.size == 2 }

        assertEquals(listOf(PushWakeUrgency.MESSAGE, PushWakeUrgency.CALL), s.torWakes.map { it.second.urgency })
    }

    @Test
    fun wake_postOutlivesItsWindow_isAbandoned() = runTest {
        var cancelled = false
        val s = sender(webPush = RecordingWebPushClient(answer = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }))
        s.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget()

        s.dispatcher.wake(PHONE_DEVICE, PushWakeUrgency.CALL)
        settleUntil { s.webPush.wakes.isNotEmpty() }
        advanceTimeBy(s.world.config.pushWakeCallCoalesce - 1.milliseconds)
        runCurrent()
        assertFalse(cancelled)

        advanceTimeBy(2.milliseconds)
        runCurrent()
        assertTrue(cancelled)
    }
}
