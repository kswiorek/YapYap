package org.yapyap.orchestrator.identity

import kotlinx.coroutines.test.runTest
import org.yapyap.persistence.DatabaseConnection
import org.yapyap.persistence.FixtureAccountId
import org.yapyap.persistence.FixtureDevicePeerId
import org.yapyap.persistence.FixtureRemotePeerId
import org.yapyap.persistence.openMemoryDatabase
import org.yapyap.persistence.seedLocalAccountAndDevice
import org.yapyap.persistence.seedPeerDevice
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The `device_services` and `device_push_targets` rows in the SQL store: what the fold commits, read back. */
class DefaultIdentityStoreDeviceServicesJvmTest {

    private var connection: DatabaseConnection? = null

    @AfterTest
    fun closeDb() {
        connection?.driver?.close()
        connection = null
    }

    private val local = FixtureDevicePeerId
    private val peer = FixtureRemotePeerId

    private suspend fun seededStore(): DefaultIdentityStore {
        connection = openMemoryDatabase()
        val db = connection!!.database
        seedLocalAccountAndDevice(db, FixtureAccountId, FixtureDevicePeerId)
        seedPeerDevice(db, FixtureAccountId, FixtureRemotePeerId)
        // The global fold confirms them: only confirmed devices of active accounts offer services.
        connection!!.driver.execute(null, "UPDATE accounts SET provisional = 0", 0)
        connection!!.driver.execute(null, "UPDATE devices SET provisional = 0", 0)
        return DefaultIdentityStore(db, DeviceType.DESKTOP)
    }

    private fun point(tag: Int) = ByteArray(65) { if (it == 0) 4 else (tag + it).toByte() }

    private fun fcmGateway(projectId: String = "yapyap-push") =
        DeviceService.PushGateway(FcmClientConfig(projectId, "1:2:android:3", "api-key", "2"))

    private fun unifiedPush() = PushTarget.UnifiedPush(
        endpointUrl = "https://push.example/up/abc",
        p256dhPublicKey = point(2),
        authSecret = ByteArray(16) { it.toByte() },
    )

    @Test
    fun replaceDeviceServices_gateway_isReadBack() = runTest {
        val store = seededStore()

        store.replaceDeviceServices(peer, listOf(fcmGateway()))

        assertEquals(mapOf(peer to listOf<DeviceService>(fcmGateway())), store.getActiveDeviceServices())
    }

    @Test
    fun replaceDeviceServices_secondList_replacesTheFirst() = runTest {
        val store = seededStore()
        store.replaceDeviceServices(peer, listOf(fcmGateway("first")))

        store.replaceDeviceServices(peer, listOf(fcmGateway("another")))

        assertEquals(mapOf(peer to listOf<DeviceService>(fcmGateway("another"))), store.getActiveDeviceServices())
    }

    @Test
    fun replaceDeviceServices_emptyList_withdrawsEverything() = runTest {
        val store = seededStore()
        store.replaceDeviceServices(peer, listOf(fcmGateway()))

        store.replaceDeviceServices(peer, emptyList())

        assertTrue(store.getActiveDeviceServices().isEmpty())
    }

    @Test
    fun replaceDeviceServices_twoDevices_areKeyedApart() = runTest {
        val store = seededStore()

        store.replaceDeviceServices(local, listOf(fcmGateway("another")))
        store.replaceDeviceServices(peer, listOf(fcmGateway()))

        assertEquals(
            mapOf(local to listOf<DeviceService>(fcmGateway("another")), peer to listOf<DeviceService>(fcmGateway())),
            store.getActiveDeviceServices(),
        )
    }

    @Test
    fun getActiveDeviceServices_bannedDevice_isLeftOut() = runTest {
        val store = seededStore()
        store.replaceDeviceServices(peer, listOf(fcmGateway()))

        store.upsertChainDevice(
            deviceId = peer,
            accountId = FixtureAccountId,
            deviceType = DeviceType.DESKTOP,
            torEndpoint = TorEndpoint("peer.onion"),
            signingPublicKey = SigningPublicKey(ByteArray(32) { 1 }),
            encryptionPublicKey = EncryptionPublicKey(ByteArray(32) { 2 }),
            status = IdentityStatus.BANNED,
        )

        assertTrue(store.getActiveDeviceServices().isEmpty())
    }

    @Test
    fun setDevicePushTarget_fcm_isReadBack() = runTest {
        val store = seededStore()
        val target = PushTarget.Fcm("yapyap-push", "fcm-token")

        store.setDevicePushTarget(peer, target)

        assertEquals(target, store.getPushTarget(peer))
    }

    @Test
    fun setDevicePushTarget_unifiedPush_isReadBack() = runTest {
        val store = seededStore()

        store.setDevicePushTarget(peer, unifiedPush())

        assertEquals(unifiedPush(), store.getPushTarget(peer))
        assertNull(store.getPushTarget(local))
    }

    @Test
    fun setDevicePushTarget_alert_isReadBack() = runTest {
        val store = seededStore()
        val target = PushTarget.Alert("https://push.example/KEY")

        store.setDevicePushTarget(peer, target)

        assertEquals(target, store.getPushTarget(peer))
    }

    @Test
    fun getPushProviders_fcm_areTheDevicesOfferingThatProject() = runTest {
        val store = seededStore()
        store.replaceDeviceServices(peer, listOf(fcmGateway()))
        store.replaceDeviceServices(local, listOf(fcmGateway("another")))

        assertEquals(listOf(peer), store.getPushProviders(PushTarget.Fcm("yapyap-push", "token")))
        assertTrue(store.getPushProviders(PushTarget.Fcm("nobodys", "token")).isEmpty())
    }

    @Test
    fun getPushProviders_unifiedPushOrAlert_areTheDesktopsAndHeadlessDevices() = runTest {
        val store = seededStore()
        connection!!.driver.execute(null, "UPDATE devices SET device_type = 'ANDROID' WHERE device_id = '${peer.id}'", 0)

        assertEquals(listOf(local), store.getPushProviders(unifiedPush()))
        assertEquals(listOf(local), store.getPushProviders(PushTarget.Alert("https://push.example/KEY")))
    }

    @Test
    fun setDevicePushTarget_newTarget_replacesTheOldOne() = runTest {
        val store = seededStore()
        store.setDevicePushTarget(peer, PushTarget.Fcm("yapyap-push", "fcm-token"))

        store.setDevicePushTarget(peer, unifiedPush())

        assertEquals(unifiedPush(), store.getPushTarget(peer))
    }

    @Test
    fun setDevicePushTarget_null_clearsTheTarget() = runTest {
        val store = seededStore()
        store.setDevicePushTarget(peer, PushTarget.Fcm("yapyap-push", "fcm-token"))

        store.setDevicePushTarget(peer, null)

        assertNull(store.getPushTarget(peer))
    }

    @Test
    fun setDevicePushTarget_unknownKind_isRefusedAndKeepsTheTarget() = runTest {
        val store = seededStore()
        val target = PushTarget.Fcm("yapyap-push", "fcm-token")
        store.setDevicePushTarget(peer, target)

        assertFailsWith<IllegalArgumentException> {
            store.setDevicePushTarget(peer, PushTarget.Unknown(9, byteArrayOf(1)))
        }

        assertEquals(target, store.getPushTarget(peer))
    }

    @Test
    fun tombstoneDevice_deletesItsServicesAndPushTarget() = runTest {
        val store = seededStore()
        store.replaceDeviceServices(peer, listOf(fcmGateway()))
        store.setDevicePushTarget(peer, PushTarget.Fcm("yapyap-push", "fcm-token"))
        store.replaceDeviceServices(local, listOf(fcmGateway("another")))

        store.tombstoneDevice(peer)

        assertEquals(IdentityStatus.BANNED, store.getDeviceStatus(peer))
        assertNull(store.getPushTarget(peer))
        assertEquals(mapOf(local to listOf<DeviceService>(fcmGateway("another"))), store.getActiveDeviceServices())
    }
}
