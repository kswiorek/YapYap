package org.yapyap.orchestrator.push

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.testfixtures.FakeHostedServicesStore
import kotlin.test.Test
import kotlin.test.assertEquals

class PushGatewayKeyCheckTest {

    private val keys = FakePushGatewayKeys()
    private val gateway = HostedPushGateway(FCM_CONFIG, serviceAccount())

    @Test
    fun services_eachNewKey_isAskedAboutOnce() = runTest {
        val store = FakeHostedServicesStore(null)
        PushGatewayKeyCheck(store, keys).start(backgroundScope)
        runCurrent()
        assertEquals(emptyList(), keys.asked)

        store.services.value = HostedServices(pushGateway = gateway)
        runCurrent()
        store.services.value = HostedServices(DeviceService.IceServer(listOf("stun:a.example"), null, null), gateway)
        runCurrent()
        assertEquals(1, keys.asked.size)

        store.services.value = HostedServices(pushGateway = gateway.copy(serviceAccountJson = serviceAccount(key = "2")))
        runCurrent()
        assertEquals(2, keys.asked.size)
    }

    @Test
    fun services_checkThrows_theNextKeyIsStillAskedAbout() = runTest {
        val store = FakeHostedServicesStore(HostedServices(pushGateway = gateway))
        keys.access = { error("no connection") }
        PushGatewayKeyCheck(store, keys).start(backgroundScope)
        runCurrent()

        store.services.value = HostedServices(pushGateway = gateway.copy(serviceAccountJson = serviceAccount(key = "2")))
        runCurrent()

        assertEquals(2, keys.asked.size)
    }
}
