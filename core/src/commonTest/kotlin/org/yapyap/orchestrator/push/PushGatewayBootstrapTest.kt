package org.yapyap.orchestrator.push

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.orchestrator.fold.global.IdentityStateChange
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.identity.EncryptionPublicKey
import org.yapyap.protocol.identity.SigningPublicKey
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An import source that hands out [next] (or throws [failure]) and records [remove]. */
private class FakeImportSource(var next: PushGatewayImportRead = PushGatewayImportRead.None) : PushGatewayImportSource {
    var failure: Exception? = null
    var reads = 0
        private set
    var removed = false
        private set

    override suspend fun read(): PushGatewayImportRead {
        reads++
        failure?.let { throw it }
        return next
    }

    override suspend fun remove() {
        removed = true
    }
}

class PushGatewayBootstrapTest {

    private val fcmImport = PushGatewayImport.Fcm(
        projectId = FCM_CONFIG.projectId,
        applicationId = FCM_CONFIG.applicationId,
        apiKey = FCM_CONFIG.apiKey,
        gcmSenderId = FCM_CONFIG.gcmSenderId,
        serviceAccountJson = serviceAccount(),
    )

    private class Started(val world: PushSetupWorld, val imports: FakeImportSource)

    private suspend fun TestScope.started(
        read: PushGatewayImportRead = PushGatewayImportRead.None,
        confirmed: Boolean = true,
        readFailure: Exception? = null,
        before: suspend (PushSetupWorld) -> Unit = {},
    ): Started {
        val world = PushSetupWorld().also { it.seed(confirmed) }
        before(world)
        val imports = FakeImportSource(read).also { it.failure = readFailure }
        PushGatewayBootstrap(world.setup, imports, world.projector, world.store, world.localIdentity)
            .start(backgroundScope)
        runCurrent()
        return Started(world, imports)
    }

    @Test
    fun start_fcmImport_configuresTheGatewayAndDeletesTheImport() = runTest {
        val s = started(PushGatewayImportRead.Ready(fcmImport))

        assertEquals(FCM_CONFIG, s.world.committedGateway()?.fcm)
        assertContentEquals(serviceAccount().encodeToByteArray(), s.world.key(KeySlot.PushGatewayFcmServiceAccount))
        assertTrue(s.imports.removed)
    }

    @Test
    fun start_vapidOnlyImport_publishesAWebPushGateway() = runTest {
        val s = started(PushGatewayImportRead.Ready(PushGatewayImport.VapidOnly))

        val gateway = s.world.committedGateway()
        assertNull(gateway?.fcm)
        assertContentEquals(FakePushGatewayKeys.vapidPublicKeyOf(1), gateway?.vapidPublicKey)
        assertTrue(s.imports.removed)
    }

    @Test
    fun start_offImport_disablesTheGateway() = runTest {
        val s = started(PushGatewayImportRead.Ready(PushGatewayImport.Off)) { world ->
            world.setup.enableVapidOnly()
        }

        assertNull(s.world.committedGateway())
        assertNull(s.world.key(KeySlot.PushGatewayVapidPrivate))
        assertTrue(s.imports.removed)
    }

    @Test
    fun start_invalidImport_isKept() = runTest {
        val s = started(PushGatewayImportRead.Invalid("projectId is missing or not a string"))

        assertNull(s.world.committedGateway())
        assertFalse(s.imports.removed)
    }

    @Test
    fun start_refusedImport_isKept() = runTest {
        val mismatched = PushGatewayImport.Fcm(
            projectId = "someone-elses",
            applicationId = FCM_CONFIG.applicationId,
            apiKey = FCM_CONFIG.apiKey,
            gcmSenderId = FCM_CONFIG.gcmSenderId,
            serviceAccountJson = serviceAccount(),
        )
        val s = started(PushGatewayImportRead.Ready(mismatched))

        assertNull(s.world.committedGateway())
        assertNull(s.world.key(KeySlot.PushGatewayFcmServiceAccount))
        assertFalse(s.imports.removed)
    }

    @Test
    fun start_deviceNotConfirmed_waitsForItsAddEvent() = runTest {
        val s = started(PushGatewayImportRead.Ready(fcmImport), confirmed = false)
        assertEquals(0, s.imports.reads)

        s.world.store.upsertChainDevice(
            deviceId = LOCAL_DEVICE,
            accountId = LOCAL_ACCOUNT,
            deviceType = DeviceType.DESKTOP,
            torEndpoint = PushSetupWorld.ENDPOINT,
            signingPublicKey = SigningPublicKey(byteArrayOf(1)),
            encryptionPublicKey = EncryptionPublicKey(byteArrayOf(1)),
            status = IdentityStatus.ACTIVE,
        )
        s.world.projector.emit(IdentityStateChange.DeviceAdded(LOCAL_ACCOUNT, LOCAL_DEVICE))
        runCurrent()

        assertEquals(FCM_CONFIG, s.world.committedGateway()?.fcm)
        assertTrue(s.imports.removed)
    }

    @Test
    fun start_anotherDeviceAdded_keepsWaiting() = runTest {
        val s = started(PushGatewayImportRead.Ready(fcmImport), confirmed = false)

        s.world.projector.emit(IdentityStateChange.DeviceAdded(GATEWAY_ACCOUNT, GATEWAY_DEVICE))
        runCurrent()

        assertEquals(0, s.imports.reads)
    }

    @Test
    fun start_noImport_reconcilesTheEntryWithTheKeyring() = runTest {
        val s = started { world ->
            world.setup.configureFcm(
                FCM_CONFIG.projectId,
                FCM_CONFIG.applicationId,
                FCM_CONFIG.apiKey,
                FCM_CONFIG.gcmSenderId,
                serviceAccount(),
            )
            world.keyStore.deleteKey(KeySlot.PushGatewayFcmServiceAccount)
        }

        assertEquals(
            DeviceService.PushGateway(fcm = null, vapidPublicKey = FakePushGatewayKeys.vapidPublicKeyOf(1)),
            s.world.committedGateway(),
        )
        assertFalse(s.imports.removed)
    }

    @Test
    fun start_importUnreadable_isLogged_andTheKeyringCheckStillRuns() = runTest {
        val s = started(readFailure = IOException("permission denied")) { world ->
            world.setup.enableVapidOnly()
            world.keyStore.deleteKey(KeySlot.PushGatewayVapidPrivate)
        }

        assertNull(s.world.committedGateway())
        assertFalse(s.imports.removed)
    }
}
