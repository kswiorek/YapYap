package org.yapyap.orchestrator.runtime.identity

import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.e2ee.RecordingSignedPreKeyRotation
import org.yapyap.crypto.identity.buildAttestedDeviceIdentity
import org.yapyap.crypto.primitives.DefaultCryptoProvider
import org.yapyap.orchestrator.ServiceWorld
import org.yapyap.protocol.identity.DeviceIdentity
import org.yapyap.testfixtures.GlobalPublish
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SignedPreKeyPublisherTest {

    private val crypto = DefaultCryptoProvider()
    private val world = ServiceWorld()
    private val rotation = RecordingSignedPreKeyRotation()
    private val publisher = SignedPreKeyPublisher(rotation, world.globalEvents, world.stores.identity)

    @AfterTest
    fun closeWorld() = world.close()

    private suspend fun dueKey() {
        rotation.due = buildAttestedDeviceIdentity(crypto, "due").signedPreKey
    }

    private suspend fun insertLocalDevice(provisional: Boolean): DeviceIdentity {
        world.account(world.localAccount, provisional = provisional)
        val device = buildAttestedDeviceIdentity(crypto, "local")
        world.stores.identity.insertLocalDevice(world.localAccount, device, provisional)
        return device
    }

    private fun publishedKeys() = world.globalEvents.publishedOf<GlobalPublish.SignedKey>().map { it.key }

    @Test
    fun run_localDeviceMissing_publishesNothing() = runTest {
        dueKey()

        publisher.run()

        assertTrue(publishedKeys().isEmpty())
        assertTrue(rotation.published.isEmpty())
    }

    @Test
    fun run_localDeviceProvisional_publishesNothing() = runTest {
        dueKey()
        insertLocalDevice(provisional = true)

        publisher.run()

        assertTrue(publishedKeys().isEmpty())
        assertTrue(rotation.published.isEmpty())
    }

    @Test
    fun run_localDeviceBanned_publishesNothing() = runTest {
        dueKey()
        val device = insertLocalDevice(provisional = false)
        world.stores.identity.tombstoneDevice(device.deviceId)

        publisher.run()

        assertTrue(publishedKeys().isEmpty())
        assertTrue(rotation.published.isEmpty())
    }

    @Test
    fun run_nothingDue_publishesNothing() = runTest {
        insertLocalDevice(provisional = false)

        publisher.run()

        assertTrue(publishedKeys().isEmpty())
        assertTrue(rotation.published.isEmpty())
    }

    @Test
    fun run_dueKeyOnConfirmedActiveDevice_publishesItAndMarksItPublished() = runTest {
        dueKey()
        insertLocalDevice(provisional = false)
        val due = checkNotNull(rotation.due)

        publisher.run()

        assertEquals(listOf(due), publishedKeys())
        assertEquals(listOf(due.id), rotation.published)
    }

    @Test
    fun run_publishFails_doesNotMarkPublished() = runTest {
        dueKey()
        insertLocalDevice(provisional = false)
        world.globalEvents.onPublish = { throw IllegalStateException("frontier unavailable") }

        assertFailsWith<IllegalStateException> { publisher.run() }

        assertTrue(rotation.published.isEmpty())
    }
}
