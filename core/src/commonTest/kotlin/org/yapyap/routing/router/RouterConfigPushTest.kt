package org.yapyap.routing.router

import org.yapyap.protocol.envelopes.PushWakeUrgency
import org.yapyap.transport.push.FCM_MAX_TTL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days

class RouterConfigPushTest {

    @Test
    fun pushWakeTtl_message_isTheMessagesLifetime() {
        val config = RouterConfig()

        assertEquals(config.binaryEnvelopeLifetime, config.pushWakeTtl(PushWakeUrgency.MESSAGE))
        assertEquals(config.pushWakeCallTtl, config.pushWakeTtl(PushWakeUrgency.CALL))
    }

    @Test
    fun pushWakeTtl_messageLifetimeBeyondFcmsMaximum_isCapped() {
        val config = RouterConfig(binaryEnvelopeLifetime = 40.days)

        assertEquals(FCM_MAX_TTL, config.pushWakeTtl(PushWakeUrgency.MESSAGE))
    }

    @Test
    fun pushWindows_followTheUrgency() {
        val config = RouterConfig()

        assertEquals(config.pushWakeMessageCoalesce, config.pushWakeCoalesce(PushWakeUrgency.MESSAGE))
        assertEquals(config.pushWakeCallCoalesce, config.pushWakeCoalesce(PushWakeUrgency.CALL))
        assertEquals(config.pushGatewayMessageCoalesce, config.pushGatewayCoalesce(PushWakeUrgency.MESSAGE))
        assertEquals(config.pushGatewayCallCoalesce, config.pushGatewayCoalesce(PushWakeUrgency.CALL))
    }

    @Test
    fun init_nonPositivePushValues_areRefused() {
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushWakeMessageCoalesce = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushGatewayCallCoalesce = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushGatewayMaxInFlight = 0) }
        assertFailsWith<IllegalArgumentException> { RouterConfig(pushWakeCallTtl = Duration.ZERO) }
    }
}
