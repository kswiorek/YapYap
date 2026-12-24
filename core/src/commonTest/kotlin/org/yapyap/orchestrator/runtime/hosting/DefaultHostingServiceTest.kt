package org.yapyap.orchestrator.runtime.hosting

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.orchestrator.push.FCM_CONFIG
import org.yapyap.orchestrator.push.FakePushGatewayKeys
import org.yapyap.orchestrator.push.FcmAccess
import org.yapyap.orchestrator.push.serviceAccount
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.testfixtures.FakeHostedServicesStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DefaultHostingServiceTest {

    private val store = FakeHostedServicesStore()
    private val keys = FakePushGatewayKeys()
    private val service = DefaultHostingService(store, keys)

    private val turn = HostedIceServer(listOf("turn:relay.example:3478"), "user", "secret")
    private val hostedTurn = DeviceService.IceServer(turn.urls, turn.username, turn.credential)
    private val gateway = HostedPushGateway(FCM_CONFIG, serviceAccount())

    @Test
    fun setAndRemove_eachService_leavesTheOther() = runTest {
        assertEquals(Outcome.Published, service.setIceServer(turn))
        assertEquals(Outcome.Published, service.setPushGateway(FCM_CONFIG, serviceAccount()))
        assertEquals(HostedServices(hostedTurn, gateway), store.services.value)

        assertEquals(Outcome.Published, service.removeIceServer())
        assertEquals(HostedServices(pushGateway = gateway), store.services.value)

        assertEquals(Outcome.Published, service.removePushGateway())
        assertEquals(HostedServices(), store.services.value)
    }

    @Test
    fun setIceServer_oneWebRtcCouldNotUse_isRefused() = runTest {
        val unusable = listOf(
            turn.copy(urls = emptyList()),
            turn.copy(urls = listOf("https://relay.example")),
            turn.copy(urls = listOf("turn:relay.example:80800")),
            turn.copy(username = null),
            turn.copy(credential = ""),
            turn.copy(credential = "x".repeat(300)),
        )
        for (server in unusable) {
            assertEquals(Outcome.Refused(HostingRefusal.InvalidIceServer), service.setIceServer(server), "$server")
        }
        assertEquals(HostedServices(), store.services.value)
    }

    @Test
    fun setPushGateway_keyGoogleDoesNotLetIn_isRefusedAndNotWritten() = runTest {
        assertEquals(
            Outcome.Refused(HostingRefusal.InvalidServiceAccountJson),
            service.setPushGateway(FCM_CONFIG, """{"type":"authorized_user"}"""),
        )
        assertTrue(keys.asked.isEmpty())
        for ((access, refusal) in mapOf(
            FcmAccess.DENIED to HostingRefusal.AccessDenied,
            FcmAccess.UNKNOWN to HostingRefusal.AccessNotChecked,
        )) {
            keys.access = { access }
            assertEquals(Outcome.Refused(refusal), service.setPushGateway(FCM_CONFIG, serviceAccount()))
        }
        assertEquals(HostedServices(), store.services.value)
    }

    @Test
    fun changes_unreadableFile_areRefused() = runTest {
        store.fileReadable.value = false
        val refused = Outcome.Refused(HostingRefusal.FileUnreadable)

        assertEquals(refused, service.setIceServer(turn))
        assertEquals(refused, service.setPushGateway(FCM_CONFIG, serviceAccount()))
        assertEquals(refused, service.removePushGateway())
        assertEquals(HostedServices(), store.services.value)
    }

    @Test
    fun services_followTheFile_withoutTheKey() = runTest {
        service.start(backgroundScope)
        store.services.value = HostedServices(hostedTurn, gateway)
        runCurrent()
        assertEquals(HostedServicesView(turn, FCM_CONFIG), service.services.value)

        store.fileReadable.value = false
        runCurrent()
        assertFalse(service.fileReadable.value)
        assertEquals(HostedServicesView(turn, FCM_CONFIG), service.services.value)
    }

    @Test
    fun toString_leavesTheSecretsOut() {
        assertTrue("key-1" !in HostedServices(pushGateway = gateway).toString())
        assertTrue("secret" !in HostedServices(iceServer = hostedTurn).toString())
        assertTrue("secret" !in HostedServicesView(turn, null).toString())
    }
}
