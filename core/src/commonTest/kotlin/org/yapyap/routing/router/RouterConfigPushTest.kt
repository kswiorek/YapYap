package org.yapyap.routing.router

import org.yapyap.transport.push.FCM_MAX_TTL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class RouterConfigPushTest {

    @Test
    fun pushWakeTtl_isTheMessagesLifetime_cappedAtFcmsMaximum() {
        assertEquals(RouterConfig().binaryEnvelopeLifetime, RouterConfig().pushWakeTtl)
        assertEquals(FCM_MAX_TTL, RouterConfig(binaryEnvelopeLifetime = FCM_MAX_TTL + 1.days).pushWakeTtl)
    }

    @Test
    fun init_pushValuesOutOfRange_areRefused() {
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushWakeCallAttemptTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushGatewaySendTimeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushGatewayMaxInFlight = 0) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushWakeCallWindow = Duration.ZERO) }
    }
}
