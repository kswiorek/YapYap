package org.yapyap.orchestrator.push

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.logging.AppLog
import org.yapyap.logging.AppLogger
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import org.yapyap.logging.NoopAppLogger
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.testfixtures.FakeHostedServicesStore
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class PushGatewayKeyCheckTest {

    private val keys = FakePushGatewayKeys()
    private val gateway = HostedPushGateway(FCM_CONFIG, serviceAccount())
    private val otherKey = gateway.copy(serviceAccountJson = serviceAccount(key = "2"))
    private val logged = mutableListOf<String>()

    @BeforeTest
    fun recordTheLog() = AppLog.init(object : AppLogger by NoopAppLogger {
        override fun info(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
            logged += message
        }

        override fun warn(component: LogComponent, event: LogEvent, message: String, fields: Map<String, Any?>) {
            logged += message
        }
    })

    @AfterTest
    fun resetTheLog() = AppLog.reset()

    private fun TestScope.started(services: HostedServices?): FakeHostedServicesStore {
        val store = FakeHostedServicesStore(services)
        val config = OrchestratorConfig(pushGatewayKeyCheckDelay = 1.minutes, pushGatewayKeyCheckMaxDelay = 1.hours)
        PushGatewayKeyCheck(store, keys, MutableStateFlow(config)).start(backgroundScope)
        runCurrent()
        return store
    }

    @Test
    fun services_aKeyGoogleLetsIn_isAskedAboutOnce() = runTest {
        val store = started(null)
        assertEquals(emptyList(), keys.asked)

        store.services.value = HostedServices(pushGateway = gateway)
        runCurrent()
        store.services.value = HostedServices(DeviceService.IceServer(listOf("stun:a.example"), null, null), gateway)
        advanceTimeBy(5.hours)
        assertEquals(1, keys.asked.size)
        assertEquals(listOf("The push gateway's key works"), logged)

        store.services.value = HostedServices(pushGateway = otherKey)
        runCurrent()
        assertEquals(2, keys.asked.size)
    }

    @Test
    fun services_noAnswerYet_asksAgain_andLogsOnlyNewAnswers() = runTest {
        keys.access = { FcmAccess.UNKNOWN }
        started(HostedServices(pushGateway = gateway))
        advanceTimeBy(1.minutes + 1.seconds)
        assertEquals(2, keys.asked.size)

        keys.access = { FcmAccess.DENIED }
        advanceTimeBy(2.minutes)
        keys.access = { FcmAccess.GRANTED }
        advanceTimeBy(10.hours)

        assertEquals(4, keys.asked.size)
        assertEquals(
            listOf(
                "Google did not answer whether the push gateway's key works",
                "Google does not let the push gateway's key push for the project",
                "The push gateway's key works",
            ),
            logged,
        )
    }

    @Test
    fun services_gatewayRemoved_isNotAskedAboutAnyMore() = runTest {
        keys.access = { FcmAccess.DENIED }
        val store = started(HostedServices(pushGateway = gateway))

        store.services.value = HostedServices()
        advanceTimeBy(5.hours)

        assertEquals(1, keys.asked.size)
    }

    @Test
    fun services_checkThrows_theNextKeyIsStillAskedAbout() = runTest {
        keys.access = { error("no connection") }
        val store = started(HostedServices(pushGateway = gateway))

        store.services.value = HostedServices(pushGateway = otherKey)
        runCurrent()

        assertEquals(2, keys.asked.size)
    }
}
