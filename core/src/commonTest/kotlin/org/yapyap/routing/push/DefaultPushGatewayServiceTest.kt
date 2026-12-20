package org.yapyap.routing.push

import kotlinx.coroutines.CompletableDeferred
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
import org.yapyap.routing.router.PushGatewayFailure
import org.yapyap.routing.router.PushGatewayStats
import org.yapyap.routing.router.RouterConfig
import org.yapyap.testfixtures.FakePushGatewayCredentials
import org.yapyap.testfixtures.RecordingFcmClient
import org.yapyap.testfixtures.RecordingWebPushClient
import org.yapyap.transport.push.PushSendResult
import org.yapyap.transport.push.TEST_PROJECT_ID
import org.yapyap.transport.push.VapidKeyPair
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class DefaultPushGatewayServiceTest {

    private class Gateway(
        val world: PushTestWorld,
        val fcm: RecordingFcmClient,
        val webPush: RecordingWebPushClient,
        val credentials: FakePushGatewayCredentials,
        val service: DefaultPushGatewayService,
    )

    private suspend fun TestScope.gateway(
        deviceStatuses: Map<PeerId, IdentityStatus> = emptyMap(),
        routerConfig: RouterConfig = RouterConfig(),
        fcm: RecordingFcmClient = RecordingFcmClient(),
        webPush: RecordingWebPushClient = RecordingWebPushClient(),
        credentials: FakePushGatewayCredentials? = null,
    ): Gateway {
        val world = PushTestWorld(deviceStatuses, routerConfig)
        val slots = credentials ?: FakePushGatewayCredentials(fcmSlot = serviceAccountJson().encodeToByteArray())
        val service = DefaultPushGatewayService(world.ctx, fcm, webPush, slots)
        service.runIn(backgroundScope)
        return Gateway(world, fcm, webPush, slots, service)
    }

    private fun fcmTarget(token: String = "token-one", gateway: PeerId = LOCAL_DEVICE) = PushTarget.Fcm(gateway, token)

    private fun wake(target: PeerId = PHONE_DEVICE, urgency: PushWakeUrgency = PushWakeUrgency.MESSAGE) =
        SystemPayload.PushWake(targetDeviceId = target, urgency = urgency)

    @Test
    fun onPushWake_fcmTargetNamingThisGateway_forwardsWithTheMessageTtl() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.service.stats.value.forwarded == 1L }

        val sent = g.fcm.wakes.single()
        assertEquals(fcmTarget(), sent.target)
        assertEquals(PushWakeUrgency.MESSAGE, sent.urgency)
        assertEquals(g.world.config.binaryEnvelopeLifetime, sent.ttl)
        assertEquals(TEST_PROJECT_ID, sent.account.projectId)
        assertNull(g.service.stats.value.lastFailure)
    }

    @Test
    fun onPushWake_call_forwardsWithTheCallTtl() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake(urgency = PushWakeUrgency.CALL))
        settleUntil { g.fcm.wakes.isNotEmpty() }

        assertEquals(PushWakeUrgency.CALL, g.fcm.wakes.single().urgency)
        assertEquals(g.world.config.pushWakeCallTtl, g.fcm.wakes.single().ttl)
    }

    @Test
    fun onPushWake_targetNamesAnotherGateway_isDropped() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget(gateway = OTHER_GATEWAY_DEVICE)
        g.world.identity.pushTargets[SECOND_PHONE_DEVICE] = unifiedPushTarget(gateway = null)

        g.service.onPushWake(SENDER_DEVICE, wake(PHONE_DEVICE))
        g.service.onPushWake(SENDER_DEVICE, wake(SECOND_PHONE_DEVICE))
        runCurrent()

        assertTrue(g.fcm.wakes.isEmpty())
        assertTrue(g.webPush.wakes.isEmpty())
    }

    @Test
    fun onPushWake_targetWithoutPushTarget_isDropped() = runTest {
        val g = gateway()

        g.service.onPushWake(SENDER_DEVICE, wake())
        runCurrent()

        assertTrue(g.fcm.wakes.isEmpty())
    }

    @Test
    fun onPushWake_unknownOrBannedSource_isDropped() = runTest {
        val g = gateway(deviceStatuses = mapOf(SENDER_DEVICE to IdentityStatus.BANNED))
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(STRANGER_DEVICE, wake())
        g.service.onPushWake(SENDER_DEVICE, wake())
        runCurrent()

        assertTrue(g.fcm.wakes.isEmpty())
    }

    @Test
    fun onPushWake_bannedTarget_isDropped() = runTest {
        val g = gateway(deviceStatuses = mapOf(PHONE_DEVICE to IdentityStatus.BANNED))
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        runCurrent()

        assertTrue(g.fcm.wakes.isEmpty())
    }

    @Test
    fun onPushWake_noFcmKeyStored_isDropped_andTheKeyIsReadAgainOnTheNextWake() = runTest {
        val credentials = FakePushGatewayCredentials(fcmSlot = null)
        val g = gateway(credentials = credentials)
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { credentials.fcmReads == 1 }
        assertTrue(g.fcm.wakes.isEmpty())

        credentials.fcmSlot = serviceAccountJson().encodeToByteArray()
        g.world.clock.advanceBy(g.world.config.pushGatewayMessageCoalesce)
        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.fcm.wakes.isNotEmpty() }

        assertEquals(2, credentials.fcmReads)
    }

    @Test
    fun onPushWake_storedFcmKeyUnusable_isDropped() = runTest {
        val credentials = FakePushGatewayCredentials(fcmSlot = """{"type":"service_account"}""".encodeToByteArray())
        val g = gateway(credentials = credentials)
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { credentials.fcmReads == 1 }

        assertTrue(g.fcm.wakes.isEmpty())
    }

    @Test
    fun onPushWake_twoWakes_readTheKeyOnce_andShareOneParsedAccount() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()
        g.world.identity.pushTargets[SECOND_PHONE_DEVICE] = fcmTarget(token = "token-two")

        g.service.onPushWake(SENDER_DEVICE, wake(PHONE_DEVICE))
        g.service.onPushWake(SENDER_DEVICE, wake(SECOND_PHONE_DEVICE))
        settleUntil { g.fcm.wakes.size == 2 }

        // One parsed account is what lets the FCM sender reuse its access token.
        assertEquals(1, g.credentials.fcmReads)
        assertSame(g.fcm.wakes[0].account, g.fcm.wakes[1].account)
    }

    @Test
    fun onPushWake_unifiedPushTargetNamingThisGateway_postsWithTheGatewaysVapidKey() = runTest {
        val vapid = VapidKeyPair.generate()
        val g = gateway(credentials = FakePushGatewayCredentials(vapidSlot = vapid.encodePrivateKey()))
        g.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget(gateway = LOCAL_DEVICE)

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.webPush.wakes.isNotEmpty() }

        val sent = g.webPush.wakes.single()
        assertEquals(unifiedPushTarget(gateway = LOCAL_DEVICE), sent.target)
        assertContentEquals(vapid.publicKey, sent.vapid?.publicKey)
        assertEquals(g.world.config.binaryEnvelopeLifetime, sent.ttl)
    }

    @Test
    fun reloadCredentials_afterTheKeyIsReplaced_theNextWakeSignsWithTheNewKey() = runTest {
        val first = VapidKeyPair.generate()
        val second = VapidKeyPair.generate()
        val credentials = FakePushGatewayCredentials(vapidSlot = first.encodePrivateKey())
        val g = gateway(credentials = credentials)
        g.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget(gateway = LOCAL_DEVICE)
        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.webPush.wakes.size == 1 }

        credentials.vapidSlot = second.encodePrivateKey()
        g.service.reloadCredentials()
        g.world.clock.advanceBy(g.world.config.pushGatewayMessageCoalesce)
        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.webPush.wakes.size == 2 }

        assertContentEquals(first.publicKey, g.webPush.wakes[0].vapid?.publicKey)
        assertContentEquals(second.publicKey, g.webPush.wakes[1].vapid?.publicKey)
        assertEquals(2, credentials.vapidReads)
    }

    @Test
    fun onPushWake_unifiedPushWithoutVapidKey_isDropped() = runTest {
        val credentials = FakePushGatewayCredentials()
        val g = gateway(credentials = credentials)
        g.world.identity.pushTargets[PHONE_DEVICE] = unifiedPushTarget(gateway = LOCAL_DEVICE)

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { credentials.vapidReads == 1 }

        assertTrue(g.webPush.wakes.isEmpty())
    }

    @Test
    fun onPushWake_twoSendersWithinTheWindow_forwardsOnce_andAgainAfterIt() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        g.service.onPushWake(OTHER_GATEWAY_DEVICE, wake())
        settleUntil { g.fcm.wakes.isNotEmpty() }
        g.world.clock.advanceBy(g.world.config.pushGatewayMessageCoalesce - 1.milliseconds)
        g.service.onPushWake(SENDER_DEVICE, wake())
        runCurrent()
        assertEquals(1, g.fcm.wakes.size)

        g.world.clock.advanceBy(1.milliseconds)
        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.fcm.wakes.size == 2 }
    }

    @Test
    fun onPushWake_callWithinAMessagesWindow_isStillForwarded() = runTest {
        val g = gateway()
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake(urgency = PushWakeUrgency.MESSAGE))
        g.service.onPushWake(SENDER_DEVICE, wake(urgency = PushWakeUrgency.CALL))
        settleUntil { g.fcm.wakes.size == 2 }

        assertEquals(listOf(PushWakeUrgency.MESSAGE, PushWakeUrgency.CALL), g.fcm.wakes.map { it.urgency }.sorted())
    }

    @Test
    fun onPushWake_tokenUnregistered_isNotForwardedAgainUntilTheDevicePublishesAnother() = runTest {
        val fcm = RecordingFcmClient(answer = { PushSendResult.TokenUnregistered })
        val g = gateway(fcm = fcm)
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.service.stats.value.lastFailure == PushGatewayFailure.TOKEN_UNREGISTERED }
        g.world.clock.advanceBy(g.world.config.pushGatewayMessageCoalesce)
        g.service.onPushWake(SENDER_DEVICE, wake())
        runCurrent()
        assertEquals(1, fcm.wakes.size)

        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget(token = "token-renewed")
        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { fcm.wakes.size == 2 }

        assertEquals("token-renewed", fcm.wakes.last().target.token)
    }

    @Test
    fun onPushWake_sendNotAccepted_isRecordedAsTheLastFailure() = runTest {
        val failure = PushSendResult.TransientFailure(statusCode = 503, detail = "UNAVAILABLE")
        val g = gateway(fcm = RecordingFcmClient(answer = { failure }))
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake())
        settleUntil { g.service.stats.value.lastFailure != null }

        assertEquals(
            PushGatewayStats(0, PushGatewayFailure.TRANSIENT_FAILURE, g.world.clock.now()),
            g.service.stats.value,
        )
    }

    @Test
    fun onPushWake_eachRefusal_isRecordedAsItsFailureKind() = runTest {
        val kinds = listOf(
            PushSendResult.TokenUnregistered to PushGatewayFailure.TOKEN_UNREGISTERED,
            PushSendResult.AuthFailed to PushGatewayFailure.AUTH_FAILED,
            PushSendResult.QuotaExceeded to PushGatewayFailure.QUOTA_EXCEEDED,
            PushSendResult.Rejected(statusCode = 400, detail = "INVALID_ARGUMENT") to PushGatewayFailure.REJECTED,
            PushSendResult.TransientFailure(statusCode = null, detail = "IOException") to
                    PushGatewayFailure.TRANSIENT_FAILURE,
        )
        for ((result, failure) in kinds) {
            val g = gateway(fcm = RecordingFcmClient(answer = { result }))
            g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

            g.service.onPushWake(SENDER_DEVICE, wake())
            settleUntil { g.service.stats.value.lastFailure != null }

            assertEquals(failure, g.service.stats.value.lastFailure, "for $result")
        }
    }

    @Test
    fun onPushWake_moreWakesThanMaxInFlight_sendsTheRestAsSendsFinish() = runTest {
        val release = CompletableDeferred<Unit>()
        val fcm = RecordingFcmClient(answer = {
            release.await()
            PushSendResult.Delivered
        })
        val g = gateway(routerConfig = RouterConfig(pushGatewayMaxInFlight = 2), fcm = fcm)
        listOf(PHONE_DEVICE, SECOND_PHONE_DEVICE, THIRD_PHONE_DEVICE).forEachIndexed { i, device ->
            g.world.identity.pushTargets[device] = fcmTarget(token = "token-$i")
            g.service.onPushWake(SENDER_DEVICE, wake(device))
        }

        settleUntil { fcm.wakes.size == 2 }
        repeat(5) { runCurrent() }
        assertEquals(2, fcm.wakes.size)

        release.complete(Unit)
        settleUntil { g.service.stats.value.forwarded == 3L }
    }

    @Test
    fun onPushWake_sendOutlivesItsWindow_isAbandoned() = runTest {
        var cancelled = false
        val fcm = RecordingFcmClient(answer = {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })
        val g = gateway(fcm = fcm)
        g.world.identity.pushTargets[PHONE_DEVICE] = fcmTarget()

        g.service.onPushWake(SENDER_DEVICE, wake(urgency = PushWakeUrgency.CALL))
        settleUntil { fcm.wakes.isNotEmpty() }
        advanceTimeBy(g.world.config.pushGatewayCallCoalesce - 1.milliseconds)
        runCurrent()
        assertFalse(cancelled)

        advanceTimeBy(2.milliseconds)
        runCurrent()
        assertTrue(cancelled)
        assertEquals(0L, g.service.stats.value.forwarded)
    }

    @Test
    fun stats_beforeAnyWake_areEmpty() = runTest {
        val g = gateway()

        assertEquals(PushGatewayStats(), g.service.stats.value)
    }
}
