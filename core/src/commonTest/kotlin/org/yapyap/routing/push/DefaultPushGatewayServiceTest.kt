package org.yapyap.routing.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.TEST_PROJECT_ID
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPushGatewayServiceTest {

    private class Gateway(
        val world: PushTestWorld,
        val fcm: RecordingFcmClient,
        val webPush: RecordingWebPushClient,
        val credentials: FakePushGatewayCredentials,
        val service: DefaultPushGatewayService,
    ) {
        val stats: PushGatewayStats get() = service.stats.value

        suspend fun ask(phone: PeerId = PHONE_DEVICE, source: PeerId = SENDER_DEVICE): WakeAnswer =
            service.forward(source, phone, until = world.clock.now() + world.config.pushWakeMessageAttemptTimeout)
    }

    private suspend fun gateway(
        deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
        routerConfig: RouterConfig = RouterConfig(),
        fcm: RecordingFcmClient = RecordingFcmClient(),
        webPush: RecordingWebPushClient = RecordingWebPushClient(),
        credentials: FakePushGatewayCredentials? = null,
    ): Gateway {
        val world = PushTestWorld(deviceStatuses, routerConfig)
        world.identity.fcmProviders[PROJECT] = listOf(LOCAL_DEVICE)
        world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token-one")
        val slots = credentials ?: FakePushGatewayCredentials(fcmKey = serviceAccountJson())
        return Gateway(world, fcm, webPush, slots, DefaultPushGatewayService(world.ctx, fcm, webPush, slots))
    }

    @Test
    fun forward_fcmTargetOfAnOfferedProject_pushesAndAccepts() = runTest {
        val g = gateway()

        assertTrue(g.service.serves(PHONE_DEVICE))
        assertEquals(WakeAnswer.ACCEPTED, g.ask())

        val sent = g.fcm.wakes.single()
        assertEquals(PushTarget.Fcm(PROJECT, "token-one"), sent.target)
        assertEquals(g.world.config.pushWakeTtl, sent.ttl)
        assertEquals(TEST_PROJECT_ID, sent.account.projectId)
        assertEquals(PushGatewayStats(forwarded = 1), g.stats)
    }

    /** One reason to refuse a request, set up on a gateway that would otherwise push. */
    private class Refusal(
        val case: String,
        val arrange: (Gateway) -> Unit = {},
        val deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
        val routerConfig: RouterConfig = RouterConfig(),
        val source: PeerId = SENDER_DEVICE,
        val phone: PeerId = PHONE_DEVICE,
    )

    @Test
    fun forward_eachReasonToRefuse_declinesAndPushesNothing() = runTest {
        val alert = PushTarget.Alert("https://push.example/KEY")
        val refusals = listOf(
            Refusal("project not offered here", { it.world.identity.fcmProviders[PROJECT] = listOf(OTHER_GATEWAY_DEVICE) }),
            Refusal("no push target", phone = SECOND_PHONE_DEVICE),
            Refusal("unknown source", source = STRANGER_DEVICE),
            Refusal("banned source", deviceStatuses = mapOf(SENDER_DEVICE to IdentityStatus.BANNED)),
            Refusal("banned target", deviceStatuses = mapOf(PHONE_DEVICE to IdentityStatus.BANNED)),
            Refusal(
                "UnifiedPush with forwarding off",
                { it.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget() },
                routerConfig = RouterConfig(forwardUnifiedPush = false),
            ),
            Refusal(
                "alert with forwarding off",
                { it.world.identity.pushTargets[PHONE_DEVICE] = alert },
                routerConfig = RouterConfig(forwardUnifiedPush = false),
            ),
        )
        for (refusal in refusals) {
            val g = gateway(deviceStatuses = refusal.deviceStatuses, routerConfig = refusal.routerConfig)
            refusal.arrange(g)

            assertEquals(WakeAnswer.DECLINED, g.ask(refusal.phone, refusal.source), refusal.case)
            assertTrue(g.fcm.wakes.isEmpty() && g.webPush.wakes.isEmpty() && g.webPush.alerts.isEmpty(), refusal.case)
        }
    }

    @Test
    fun serves_projectThisDeviceDoesNotOffer_isFalse() = runTest {
        val g = gateway()
        g.world.identity.fcmProviders[PROJECT] = listOf(OTHER_GATEWAY_DEVICE)

        assertFalse(g.service.serves(PHONE_DEVICE))
    }

    @Test
    fun forward_unifiedPush_postsWhileForwardingIsOn() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget()

        assertEquals(WakeAnswer.ACCEPTED, g.ask())

        assertEquals(unifiedPushTarget(), g.webPush.wakes.single().target)
    }

    @Test
    fun forward_alertTarget_isPostedToWhileForwardingIsOn() = runTest {
        val target = PushTarget.Alert("https://push.example/KEY")
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = target

        assertEquals(WakeAnswer.ACCEPTED, g.ask())

        assertEquals(listOf(target), g.webPush.alerts)
        assertTrue(g.webPush.wakes.isEmpty())
    }

    @Test
    fun forward_noKey_isUnavailable_andTheKeyIsReadAgainNextTime() = runTest {
        val g = gateway(credentials = FakePushGatewayCredentials(fcmKey = null))

        assertEquals(WakeAnswer.UNAVAILABLE, g.ask())
        assertEquals(PushGatewayFailure.AUTH_FAILED, g.stats.lastFailure)
        g.credentials.fcmKey = serviceAccountJson()

        assertEquals(WakeAnswer.ACCEPTED, g.ask())
    }

    @Test
    fun forward_afterTheKeyIsReplaced_signsWithTheNewKey() = runTest {
        val g = gateway()
        g.ask()

        g.credentials.fcmKey = serviceAccountJson("client_email" to "other@push")
        g.world.clock.advanceBy(g.world.config.pushGatewayCoalesce)
        g.ask()

        assertEquals("other@push", g.fcm.wakes.last().account.clientEmail)
    }

    @Test
    fun forward_repeatWithinTheWindow_isAcceptedWithoutAnotherPush() = runTest {
        val g = gateway()

        g.ask()
        g.world.clock.advanceBy(g.world.config.pushGatewayCoalesce - 1.milliseconds)
        assertEquals(WakeAnswer.ACCEPTED, g.ask(source = OTHER_GATEWAY_DEVICE))
        assertEquals(1, g.fcm.wakes.size)

        g.world.clock.advanceBy(1.milliseconds)
        g.ask()
        assertEquals(2, g.fcm.wakes.size)
    }

    @Test
    fun forward_whileAnotherIsBeingSent_takesItsResult() = runTest {
        val first = CompletableDeferred<PushSendResult>()
        val g = gateway(fcm = RecordingFcmClient(answer = { first.await() }))

        val answers = List(2) { async { g.ask() } }
        runCurrent()
        assertEquals(1, g.fcm.wakes.size)
        first.complete(PushSendResult.Delivered)

        assertEquals(listOf(WakeAnswer.ACCEPTED, WakeAnswer.ACCEPTED), answers.awaitAll())
        assertEquals(1, g.fcm.wakes.size)
    }

    @Test
    fun forward_whileAnotherThatFailsIsBeingSent_isSentItself() = runTest {
        val first = CompletableDeferred<PushSendResult>()
        var sends = 0
        val g = gateway(fcm = RecordingFcmClient(answer = { if (sends++ == 0) first.await() else PushSendResult.Delivered }))

        // A call that arrives while a message's push is failing.
        val message = async { g.ask() }
        runCurrent()
        assertEquals(1, g.fcm.wakes.size)
        val call = async { g.ask() }
        runCurrent()
        first.complete(PushSendResult.TransientFailure(503, null))

        assertEquals(WakeAnswer.UNAVAILABLE, message.await())
        assertEquals(WakeAnswer.ACCEPTED, call.await())
        assertEquals(2, g.fcm.wakes.size)
    }

    @Test
    fun forward_stillInLineWhenItsAskerGaveUp_pushesNothing() = runTest {
        val first = CompletableDeferred<PushSendResult>()
        val g = gateway(fcm = RecordingFcmClient(answer = { first.await() }))

        val sent = async { g.ask() }
        runCurrent()
        assertEquals(1, g.fcm.wakes.size)
        val inLine = async { g.ask() }
        runCurrent()
        g.world.clock.advanceBy(g.world.config.pushWakeMessageAttemptTimeout)
        first.complete(PushSendResult.TransientFailure(503, null))

        assertEquals(listOf(WakeAnswer.UNAVAILABLE, WakeAnswer.UNAVAILABLE), listOf(sent, inLine).awaitAll())
        assertEquals(1, g.fcm.wakes.size)
    }

    @Test
    fun forward_tokenUnregistered_declinesUntilTheDevicePublishesAnother() = runTest {
        val g = gateway(fcm = RecordingFcmClient(answer = { PushSendResult.TokenUnregistered }))

        assertEquals(WakeAnswer.DECLINED, g.ask())
        assertEquals(WakeAnswer.DECLINED, g.ask())
        assertEquals(1, g.fcm.wakes.size)

        g.fcm.answer = { PushSendResult.Delivered }
        g.world.identity.pushTargets[PHONE_DEVICE] = PushTarget.Fcm(PROJECT, "token-two")
        assertEquals(WakeAnswer.ACCEPTED, g.ask())
    }

    @Test
    fun forward_eachRefusalByThePushService_answersAndIsRecorded() = runTest {
        val unavailable = WakeAnswer.UNAVAILABLE
        val cases = listOf(
            Triple(PushSendResult.AuthFailed, unavailable, PushGatewayFailure.AUTH_FAILED),
            Triple(PushSendResult.QuotaExceeded, unavailable, PushGatewayFailure.QUOTA_EXCEEDED),
            Triple(PushSendResult.Rejected(400, null), unavailable, PushGatewayFailure.REJECTED),
            Triple(PushSendResult.TransientFailure(503, null), unavailable, PushGatewayFailure.TRANSIENT_FAILURE),
            Triple(PushSendResult.TokenUnregistered, WakeAnswer.DECLINED, PushGatewayFailure.TOKEN_UNREGISTERED),
        )
        for ((result, answer, failure) in cases) {
            val g = gateway(fcm = RecordingFcmClient(answer = { result }))

            assertEquals(answer, g.ask(), "$result")
            assertEquals(PushGatewayStats(0, failure, g.world.clock.now()), g.stats, "$result")
        }
    }

    @Test
    fun forward_pushServiceDoesNotAnswer_isUnavailableAfterTheTimeout() = runTest {
        val g = gateway(fcm = RecordingFcmClient(answer = { awaitCancellation() }))

        assertEquals(WakeAnswer.UNAVAILABLE, g.ask())
        assertEquals(PushGatewayFailure.TRANSIENT_FAILURE, g.stats.lastFailure)
    }

    @Test
    fun forward_morePhonesThanMaxInFlight_sendsTheRestAsPushesFinish() = runTest {
        val release = CompletableDeferred<Unit>()
        val g = gateway(
            routerConfig = RouterConfig(pushGatewayMaxInFlight = 2),
            fcm = RecordingFcmClient(answer = { release.await(); PushSendResult.Delivered }),
        )
        val phones = listOf(PHONE_DEVICE, SECOND_PHONE_DEVICE, THIRD_PHONE_DEVICE)
        phones.forEach { g.world.identity.pushTargets[it] = PushTarget.Fcm(PROJECT, it.id) }

        val answers = phones.map { async { g.ask(it) } }
        runCurrent()
        assertEquals(2, g.fcm.wakes.size)
        release.complete(Unit)

        assertEquals(List(3) { WakeAnswer.ACCEPTED }, answers.awaitAll())
    }

    private companion object {
        const val PROJECT = "network-push"
    }
}
