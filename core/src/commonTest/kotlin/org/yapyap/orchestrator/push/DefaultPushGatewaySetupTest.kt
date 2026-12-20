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
    private val vapidSlot = KeySlot.PushGatewayVapidPrivate

    private suspend fun world(confirmed: Boolean = true) = PushSetupWorld().also { it.seed(confirmed) }

    private suspend fun PushSetupWorld.configure(
        json: String = serviceAccount(),
        projectId: String = FCM_CONFIG.projectId,
    ): Outcome<PushGatewayConfigRefusal> =
        setup.configureFcm(projectId, FCM_CONFIG.applicationId, FCM_CONFIG.apiKey, FCM_CONFIG.gcmSenderId, json)

    private fun gateway(vapid: Int?, fcm: Boolean = true) = DeviceService.PushGateway(
        fcm = FCM_CONFIG.takeIf { fcm },
        vapidPublicKey = vapid?.let { FakePushGatewayKeys.vapidPublicKeyOf(it) },
    )

    @Test
    fun configureFcm_validKeyFile_storesTheKeysBeforePublishingTheGateway() = runTest {
        val w = world()

        val outcome = w.configure()

        assertEquals(Outcome.Published, outcome)
        assertEquals(gateway(vapid = 1), w.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), w.key(fcmSlot))
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(1), w.key(vapidSlot))
        assertTrue(w.gateway.reloads >= 1)
    }

    @Test
    fun configureFcm_sameConfigTwice_publishesOnce() = runTest {
        val w = world()

        w.configure()
        val again = w.configure()

        assertEquals(Outcome.Published, again)
        assertEquals(1, w.projector.publishedServices.size)
    }

    @Test
    fun configureFcm_newKeyFileOfTheSameProject_replacesTheKeyWithoutAChainEvent() = runTest {
        val w = world()
        w.configure()

        val outcome = w.configure(json = serviceAccount(key = "key-2"))

        assertEquals(Outcome.Published, outcome)
        assertEquals(1, w.projector.publishedServices.size)
        assertContentEquals(serviceAccount(key = "key-2").encodeToByteArray(), w.key(fcmSlot))
    }

    @Test
    fun configureFcm_keyFileOfAnotherProject_isRefusedWithoutTouchingTheKeyring() = runTest {
        val w = world()

        val outcome = w.configure(json = serviceAccount(project = "someone-elses"))

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.ProjectIdMismatch), outcome)
        assertNull(w.key(fcmSlot))
        assertNull(w.key(vapidSlot))
        assertTrue(w.projector.publishedServices.isEmpty())
    }

    @Test
    fun configureFcm_unusableKeyFile_isRefused() = runTest {
        val w = world()

        val outcome = w.configure(json = """{"type":"authorized_user"}""")

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.InvalidServiceAccountJson), outcome)
        assertNull(w.key(fcmSlot))
    }

    @Test
    fun configureFcm_blankIdentifier_isRefusedAsAnInvalidConfig() = runTest {
        val w = world()

        val outcome = w.setup.configureFcm(PROJECT_ID, " ", FCM_CONFIG.apiKey, FCM_CONFIG.gcmSenderId, serviceAccount())

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.InvalidFcmConfig), outcome)
        assertTrue(w.projector.publishedServices.isEmpty())
    }

    @Test
    fun configureFcm_keyringNotAnswering_isRefused() = runTest {
        val w = world()
        w.keyStore.unavailable = true

        val outcome = w.configure()

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.KeyringUnavailable), outcome)
        assertTrue(w.projector.publishedServices.isEmpty())
    }

    @Test
    fun configureFcm_deviceNotConfirmed_isRefusedAsNotOnboarded() = runTest {
        val w = world(confirmed = false)

        val outcome = w.configure()

        assertEquals(Outcome.Refused(PushGatewayConfigRefusal.NotOnboarded), outcome)
        assertNull(w.key(fcmSlot))
    }

    @Test
    fun configureFcm_publishRefused_putsTheKeyringBackAsItWas() = runTest {
        val w = world()
        val old = serviceAccount(key = "old").encodeToByteArray()
        w.keyStore.putKey(fcmSlot, old)
        w.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = w.configure()

        assertEquals(
            Outcome.Refused(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady)),
            outcome,
        )
        assertContentEquals(old, w.key(fcmSlot))
        assertNull(w.key(vapidSlot))
        assertNull(w.committedGateway())
    }

    @Test
    fun configureFcm_usableVapidKeyStored_keepsIt() = runTest {
        val w = world()
        w.keyStore.putKey(vapidSlot, FakePushGatewayKeys.vapidPrivateKey(7))

        w.configure()

        assertEquals(gateway(vapid = 7), w.committedGateway())
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(7), w.key(vapidSlot))
    }

    @Test
    fun configureFcm_unusableVapidKeyStored_replacesIt() = runTest {
        val w = world()
        w.keyStore.putKey(vapidSlot, byteArrayOf(1, 2, 3))

        w.configure()

        assertEquals(gateway(vapid = 1), w.committedGateway())
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(1), w.key(vapidSlot))
    }

    @Test
    fun configureFcm_deviceOffersAnotherService_keepsItInTheList() = runTest {
        val w = world()
        // No second kind is known yet (kind 2 is reserved for STUN/TURN), so a committed one is stood in for.
        val iceServers = DeviceService.Unknown(2, byteArrayOf(9))
        val reader = object : IdentityReader by w.store {
            override suspend fun getActiveDeviceServices(): Map<PeerId, List<DeviceService>> =
                mapOf(LOCAL_DEVICE to listOfNotNull(iceServers, w.committedGateway()))
        }
        val setup = DefaultPushGatewaySetup(w.keyStore, w.keys, w.projector, reader, w.localIdentity, w.gateway)

        setup.configureFcm(PROJECT_ID, FCM_CONFIG.applicationId, FCM_CONFIG.apiKey, FCM_CONFIG.gcmSenderId, serviceAccount())
        setup.disable()

        assertEquals(listOf(gateway(vapid = 1), iceServers), w.projector.publishedServices[0])
        assertEquals(listOf<DeviceService>(iceServers), w.projector.publishedServices[1])
    }

    @Test
    fun enableVapidOnly_noKeys_createsAVapidKeyAndPublishesAWebPushGateway() = runTest {
        val w = world()

        val outcome = w.setup.enableVapidOnly()

        assertEquals(Outcome.Published, outcome)
        assertEquals(gateway(vapid = 1, fcm = false), w.committedGateway())
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(1), w.key(vapidSlot))
    }

    @Test
    fun enableVapidOnly_afterAnFcmGateway_withdrawsTheProjectAndDeletesItsKey() = runTest {
        val w = world()
        w.configure()

        w.setup.enableVapidOnly()

        assertEquals(gateway(vapid = 1, fcm = false), w.committedGateway())
        assertNull(w.key(fcmSlot))
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(1), w.key(vapidSlot))
    }

    @Test
    fun enableVapidOnly_publishRefused_createsNoKey() = runTest {
        val w = world()
        w.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = w.setup.enableVapidOnly()

        assertEquals(
            Outcome.Refused(PushGatewayConfigRefusal.PublishFailed(GlobalEventRefusal.NotReady)),
            outcome,
        )
        assertNull(w.key(vapidSlot))
    }

    @Test
    fun disable_runningGateway_withdrawsTheEntryAndRemovesBothKeys() = runTest {
        val w = world()
        w.configure()
        val reloadsBefore = w.gateway.reloads

        val outcome = w.setup.disable()

        assertEquals(Outcome.Published, outcome)
        assertNull(w.committedGateway())
        assertEquals(emptyList(), w.projector.publishedServices.last())
        assertNull(w.key(fcmSlot))
        assertNull(w.key(vapidSlot))
        assertTrue(w.gateway.reloads > reloadsBefore)
    }

    @Test
    fun disable_noGateway_publishesNothing_andRemovesLeftoverKeys() = runTest {
        val w = world()
        w.keyStore.putKey(vapidSlot, FakePushGatewayKeys.vapidPrivateKey(3))

        val outcome = w.setup.disable()

        assertEquals(Outcome.Published, outcome)
        assertTrue(w.projector.publishedServices.isEmpty())
        assertNull(w.key(vapidSlot))
    }

    @Test
    fun disable_publishRefused_keepsTheGatewayAndItsKeys() = runTest {
        val w = world()
        w.configure()
        w.projector.refusal = PushSetupWorld.frontierUnavailable()

        val outcome = w.setup.disable()

        assertEquals(Outcome.Refused(GlobalEventRefusal.NotReady), outcome)
        assertEquals(gateway(vapid = 1), w.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), w.key(fcmSlot))
    }

    @Test
    fun reconcile_keysMatchTheEntry_publishesNothing() = runTest {
        val w = world()
        w.configure()

        w.setup.reconcile()

        assertEquals(1, w.projector.publishedServices.size)
    }

    @Test
    fun reconcile_serviceAccountMissing_withdrawsTheFcmProject() = runTest {
        val w = world()
        w.configure()
        w.keyStore.deleteKey(fcmSlot)

        w.setup.reconcile()

        assertEquals(gateway(vapid = 1, fcm = false), w.committedGateway())
    }

    @Test
    fun reconcile_serviceAccountOfAnotherProject_withdrawsTheFcmProject() = runTest {
        val w = world()
        w.configure()
        w.keyStore.putKey(fcmSlot, serviceAccount(project = "someone-elses").encodeToByteArray())

        w.setup.reconcile()

        assertEquals(gateway(vapid = 1, fcm = false), w.committedGateway())
    }

    @Test
    fun reconcile_anotherVapidKeyStored_publishesTheStoredOne() = runTest {
        val w = world()
        w.configure()
        w.keyStore.putKey(vapidSlot, FakePushGatewayKeys.vapidPrivateKey(5))

        w.setup.reconcile()

        assertEquals(gateway(vapid = 5), w.committedGateway())
    }

    @Test
    fun reconcile_noKeysLeft_withdrawsTheGateway() = runTest {
        val w = world()
        w.configure()
        w.keyStore.deleteKey(fcmSlot)
        w.keyStore.deleteKey(vapidSlot)

        w.setup.reconcile()

        assertNull(w.committedGateway())
        assertEquals(emptyList(), w.projector.publishedServices.last())
    }

    @Test
    fun reconcile_keyringNotAnswering_changesNothing() = runTest {
        val w = world()
        w.configure()
        w.keyStore.unavailable = true

        w.setup.reconcile()

        assertEquals(gateway(vapid = 1), w.committedGateway())
        assertEquals(1, w.projector.publishedServices.size)
    }

    @Test
    fun reconcile_noGatewayEntry_leavesTheKeyringAlone() = runTest {
        val w = world()
        w.keyStore.putKey(vapidSlot, FakePushGatewayKeys.vapidPrivateKey(2))

        w.setup.reconcile()

        assertTrue(w.projector.publishedServices.isEmpty())
        assertContentEquals(FakePushGatewayKeys.vapidPrivateKey(2), w.key(vapidSlot))
    }
}
