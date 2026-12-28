package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.identity.buildAttestedDeviceIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.orchestrator.hosting.HostedPushGateway
import org.yapyap.orchestrator.hosting.HostedServices
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.testfixtures.FakeHostedServicesStore
import org.yapyap.testfixtures.GlobalPublish
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DeviceServicesPublisherTest {

    private val crypto = DefaultCryptoProvider()
    private val turn = DeviceService.IceServer(listOf("turn:relay.example:3478"), "user", "secret")
    private val pushGateway = DeviceService.PushGateway(FcmClientConfig("project", "1:2:android:3", "key", "2"))
    private val withTurn = HostedServices(iceServer = turn)

    private val world = ServiceWorld()
    private val store = world.stores.identity
    private val account = world.localAccount

    @AfterTest
    fun closeWorld() = world.close()

    private inner class Rig(scope: TestScope, initial: HostedServices?, val device: DeviceIdentity) {
        val hosted = FakeHostedServicesStore(initial)

        /** The lists a publish got through to the end with. */
        val broadcast = mutableListOf<List<DeviceService>>()

        init {
            // As the real projector: the fold commits and announces the change, then the broadcast takes time.
            world.globalEvents.afterPublish = { publish ->
                val services = (publish as GlobalPublish.DeviceServices).services
                store.replaceDeviceServices(device.deviceId, services)
                world.globalEvents.emit(IdentityStateChange.DeviceServicesChanged(device.deviceId))
                delay(1.seconds)
                broadcast += services
            }
            DeviceServicesPublisher(hosted, world.globalEvents, store).start(scope.backgroundScope)
        }

        suspend fun insertLocalDevice(provisional: Boolean = false) {
            world.account(account, provisional = provisional)
            store.insertLocalDevice(account, device, provisional)
        }

        suspend fun announceDevice() =
            world.globalEvents.emit(IdentityStateChange.DeviceAdded(account, device.deviceId))

        fun published() = world.globalEvents.publishedOf<GlobalPublish.DeviceServices>().map { it.services }
    }

    private suspend fun TestScope.rig(initial: HostedServices?) =
        Rig(this, initial, buildAttestedDeviceIdentity(crypto, "local"))

    @Test
    fun start_confirmedDeviceWithAConfiguredServer_publishesIt() = runTest {
        val rig = rig(withTurn)
        rig.insertLocalDevice()
        rig.announceDevice()
        runCurrent()

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.published())
    }

    @Test
    fun start_provisionalDevice_waitsForItsConfirmation() = runTest {
        val rig = rig(withTurn)
        rig.insertLocalDevice(provisional = true)
        runCurrent()
        assertTrue(rig.published().isEmpty())

        rig.insertLocalDevice()
        rig.announceDevice()
        runCurrent()

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.published())
    }

    @Test
    fun identityChange_committedListUnchanged_doesNotRepublish() = runTest {
        val rig = rig(withTurn)
        rig.insertLocalDevice()
        rig.announceDevice()
        runCurrent()

        world.globalEvents.emit(IdentityStateChange.AccountAdded(AccountId("someone")))
        runCurrent()

        assertEquals(1, rig.published().size)
    }

    @Test
    fun publish_isNotCutShortByTheChangeItMakes() = runTest {
        val rig = rig(withTurn)
        rig.insertLocalDevice()
        rig.announceDevice()
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.broadcast)
        assertEquals(1, rig.published().size)
    }

    @Test
    fun fileChange_serverRemoved_publishesTheEmptyList() = runTest {
        val rig = rig(withTurn)
        rig.insertLocalDevice()
        rig.announceDevice()
        runCurrent()

        rig.hosted.services.value = HostedServices()
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf<DeviceService>(turn), emptyList()), rig.published())
    }

    @Test
    fun start_nothingHostedAndNothingCommitted_publishesNothing() = runTest {
        val rig = rig(HostedServices())
        rig.insertLocalDevice()
        rig.announceDevice()
        runCurrent()

        assertTrue(rig.published().isEmpty())
    }

    @Test
    fun fileChange_oneOfTwoServices_keepsTheOther() = runTest {
        val both = HostedServices(turn, HostedPushGateway(pushGateway.fcm, "key"))
        val rig = rig(both)
        rig.insertLocalDevice()
        rig.announceDevice()
        advanceTimeBy(2.seconds)

        rig.hosted.services.value = both.copy(iceServer = null)
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf(turn, pushGateway), listOf(pushGateway)), rig.published())
    }

    @Test
    fun fileChange_newKeyOfTheSameProject_publishesNothing() = runTest {
        val hosted = HostedServices(pushGateway = HostedPushGateway(pushGateway.fcm, "key"))
        val rig = rig(hosted)
        rig.insertLocalDevice()
        store.replaceDeviceServices(rig.device.deviceId, listOf(pushGateway))

        rig.hosted.services.value = HostedServices(pushGateway = HostedPushGateway(pushGateway.fcm, "other"))
        advanceTimeBy(2.seconds)

        assertTrue(rig.published().isEmpty())
    }

    @Test
    fun start_unreadableFile_leavesTheCommittedListUntilItIsMended() = runTest {
        val rig = rig(null)
        rig.insertLocalDevice()
        store.replaceDeviceServices(rig.device.deviceId, listOf(turn, pushGateway))
        rig.announceDevice()
        advanceTimeBy(2.seconds)
        assertTrue(rig.published().isEmpty())

        rig.hosted.services.value = withTurn
        advanceTimeBy(2.seconds)

        assertEquals(listOf(listOf<DeviceService>(turn)), rig.published())
    }
}
