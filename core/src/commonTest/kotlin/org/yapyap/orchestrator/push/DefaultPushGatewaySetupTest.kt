package org.yapyap.orchestrator.push

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.orchestrator.identity.IdentityReader
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.envelopes.DeviceService
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DefaultPushGatewaySetupTest {

    private val fcmSlot = KeySlot.PushGatewayFcmServiceAccount

    private suspend fun world() = PushSetupWorld().also { it.seed() }

    private suspend fun configure(
        w: PushSetupWorld,
        json: String = serviceAccount(),
        projectId: String = FCM_CONFIG.projectId,
    ): Outcome<PushGatewayConfigRefusal> =
        w.setup.configureFcm(FCM_CONFIG.copy(projectId = projectId), json)

    private val gateway = DeviceService.PushGateway(FCM_CONFIG)

    @Test
    fun configureFcm_validKeyFile_storesTheKeyBeforePublishingTheGateway() = runTest {
        val w = world()

        val outcome = configure(w)

        assertEquals(Outcome.Published, outcome)
        assertEquals(gateway, w.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), w.key(fcmSlot))
        assertTrue(w.gateway.reloads >= 1)
    }

    @Test
    fun configureFcm_sameConfigTwice_publishesOnce() = runTest {
        val w = world()

        configure(w)
        val again = configure(w)

        assertEquals(Outcome.Published, again)
        assertEquals(1, w.projector.publishedServices.size)
    }

    @Test
    fun configureFcm_newKeyFileOfTheSameProject_replacesTheKeyWithoutAChainEvent() = runTest {
        val w = world()
        configure(w)

        val outcome = configure(w, json = serviceAccount(key = "key-2"))

        assertEquals(Outcome.Published, outcome)
        assertEquals(1, w.projector.publishedServices.size)
        assertContentEquals(serviceAccount(key = "key-2").encodeToByteArray(), w.key(fcmSlot))
    }

    @Test
    fun configureFcm_keyOfAnotherProjectThatGoogleLetsIn_isTaken() = runTest {
        val w = world()

        val outcome = configure(w, json = serviceAccount(project = "someone-elses"))

        assertEquals(Outcome.Published, outcome)
        assertEquals(gateway, w.committedGateway())
    }

    @Test
    fun configureFcm_googleRefusesTheKeyOrDoesNotAnswer_isRefusedWithoutTouchingTheKeyring() = runTest {
        for ((access, refusal) in mapOf(
            FcmAccess.DENIED to PushGatewayConfigRefusal.AccessDenied,
            FcmAccess.UNKNOWN to PushGatewayConfigRefusal.AccessNotChecked,
        )) {
            val w = world()
            w.keys.access = { access }

            assertEquals(Outcome.Refused(refusal), configure(w))
            assertNull(w.key(fcmSlot))
            assertTrue(w.projector.publishedServices.isEmpty())
        }
    }

    @Test
    fun configureFcm_unusableKeyFile_isRefused() = runTest {
        val w = world()

        val outcome = configure(w, json = """{"type":"authorized_user"}""")

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.InvalidServiceAccountJson), outcome)
        assertNull(w.key(fcmSlot))
    }

    @Test
    fun configureFcm_keyringNotAnswering_isRefused() = runTest {
        val w = world()
        w.keyStore.unavailable = true

        val outcome = configure(w)

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.KeyringUnavailable), outcome)
        assertTrue(w.projector.publishedServices.isEmpty())
    }

    @Test
    fun configureFcm_publishRefused_putsTheKeyringBackAsItWas() = runTest {
        val w = world()
        val old = serviceAccount(key = "old").encodeToByteArray()
        w.keyStore.putKey(fcmSlot, old)
        w.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = configure(w)

        assertEquals(
            Outcome.Refused(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady)),
            outcome,
        )
        assertContentEquals(old, w.key(fcmSlot))
        assertNull(w.committedGateway())
    }

    @Test
    fun configureFcm_deviceOffersAnotherService_keepsItInTheList() = runTest {
        val w = world()
        val iceServer = DeviceService.IceServer(listOf("stun:relay.example"), null, null)
        w.store.replaceDeviceServices(LOCAL_DEVICE, listOf(iceServer))

        w.setup.configureFcm(FCM_CONFIG, serviceAccount())
        w.setup.disable()

        assertEquals(listOf(iceServer, gateway), w.projector.publishedServices[0])
        assertEquals(listOf<DeviceService>(iceServer), w.projector.publishedServices[1])
    }

    @Test
    fun disable_runningGateway_withdrawsTheEntryAndRemovesTheKey() = runTest {
        val w = world()
        configure(w)
        val reloadsBefore = w.gateway.reloads

        val outcome = w.setup.disable()

        assertEquals(Outcome.Published, outcome)
        assertNull(w.committedGateway())
        assertEquals(emptyList(), w.projector.publishedServices.last())
        assertNull(w.key(fcmSlot))
        assertTrue(w.gateway.reloads > reloadsBefore)
    }

    @Test
    fun disable_entryGoneButKeyLeft_removesTheKey() = runTest {
        val w = world()
        w.keyStore.putKey(fcmSlot, serviceAccount().encodeToByteArray())

        assertEquals(Outcome.Published, w.setup.disable())

        assertNull(w.key(fcmSlot))
        assertEquals(emptyList(), w.projector.publishedServices)
    }

    @Test
    fun disable_publishRefused_keepsTheGatewayAndItsKeys() = runTest {
        val w = world()
        configure(w)
        w.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = w.setup.disable()

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertEquals(gateway, w.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), w.key(fcmSlot))
    }
}
