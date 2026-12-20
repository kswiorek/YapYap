package org.yapyap.wiring

import kotlinx.coroutines.test.runTest
import org.yapyap.transport.push.TEST_PROJECT_ID
import org.yapyap.transport.push.serviceAccountJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DefaultPushGatewayKeysTest {

    private val keys = DefaultPushGatewayKeys()

    @Test
    fun serviceAccountProjectId_googleKeyFile_isItsProject() = runTest {
        assertEquals(TEST_PROJECT_ID, keys.serviceAccountProjectId(serviceAccountJson()))
    }

    @Test
    fun serviceAccountProjectId_unusableKeyFile_isNull() = runTest {
        assertNull(keys.serviceAccountProjectId(serviceAccountJson("private_key" to "not a key")))
        assertNull(keys.serviceAccountProjectId("not json"))
    }

    @Test
    fun vapidPublicKey_newKey_isAnUncompressedP256Point() = runTest {
        val publicKey = assertNotNull(keys.vapidPublicKey(keys.newVapidPrivateKey()))

        assertEquals(65, publicKey.size)
        assertEquals(0x04, publicKey[0].toInt())
    }

    @Test
    fun vapidPublicKey_notAKey_isNull() = runTest {
        assertNull(keys.vapidPublicKey(byteArrayOf(1, 2, 3)))
    }
}
