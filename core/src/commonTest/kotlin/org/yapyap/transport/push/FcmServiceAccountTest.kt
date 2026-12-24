package org.yapyap.transport.push

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reading a gateway's Firebase service-account key file, and never printing its key. */
class FcmServiceAccountTest {

    @Test
    fun parse_googleKeyFile_readsTheSenderFields() = runTest {
        val account = FcmServiceAccount.parse(serviceAccountJson())

        assertEquals(TEST_PROJECT_ID, account.projectId)
        assertEquals(TEST_CLIENT_EMAIL, account.clientEmail)
        assertEquals(TEST_TOKEN_URI, account.tokenUri)
    }

    @Test
    fun sign_parsedKey_verifiesWithItsPublicKey() = runTest {
        val account = FcmServiceAccount.parse(serviceAccountJson())
        val data = "header.claims".encodeToByteArray()

        val signature = account.sign(data)

        assertTrue(testRsaKeyPair().publicKey.signatureVerifier().tryVerifySignature(data, signature))
    }

    @Test
    fun parse_missingField_refusedNamingIt() = runTest {
        for (field in listOf("project_id", "client_email", "token_uri", "private_key")) {
            val error = assertFailsWith<IllegalArgumentException> {
                FcmServiceAccount.parse(serviceAccountJson(field to null))
            }
            assertTrue(error.message.orEmpty().contains(field), "message names $field: ${error.message}")
        }
    }

    @Test
    fun parse_blankField_refused() = runTest {
        assertFailsWith<IllegalArgumentException> {
            FcmServiceAccount.parse(serviceAccountJson("client_email" to " "))
        }
    }

    @Test
    fun parse_otherGoogleFile_refused() = runTest {
        // A google-services.json, say, which holds the public client config and no key.
        assertFailsWith<IllegalArgumentException> {
            FcmServiceAccount.parse("""{"project_info":{"project_id":"yapyap-push"},"client":[]}""")
        }
        assertFailsWith<IllegalArgumentException> {
            FcmServiceAccount.parse(serviceAccountJson("type" to "authorized_user"))
        }
    }

    @Test
    fun parse_plainHttpTokenUri_refused() = runTest {
        assertFailsWith<IllegalArgumentException> {
            FcmServiceAccount.parse(serviceAccountJson("token_uri" to "http://oauth2.googleapis.com/token"))
        }
    }

    @Test
    fun parse_brokenJson_refusedWithoutQuotingIt() = runTest {
        val broken = serviceAccountJson().dropLast(40)

        val error = assertFailsWith<IllegalArgumentException> { FcmServiceAccount.parse(broken) }

        assertFalse(error.message.orEmpty().contains("PRIVATE KEY"), "message quotes the input: ${error.message}")
        assertEquals(null, error.cause)
    }

    @Test
    fun parse_privateKeyNotAKey_refusedWithoutQuotingIt() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            FcmServiceAccount.parse(serviceAccountJson("private_key" to "MIIEvQIBADANBgkqhkiG9w0BAQEFAASC-SECRET"))
        }

        assertTrue(error.message.orEmpty().contains("private_key"))
        assertFalse(error.message.orEmpty().contains("SECRET"), "message quotes the key: ${error.message}")
        assertEquals(null, error.cause)
    }

    @Test
    fun toString_parsedAccount_namesProjectAndAccountOnly() = runTest {
        val printed = FcmServiceAccount.parse(serviceAccountJson()).toString()

        assertEquals("FcmServiceAccount(projectId=$TEST_PROJECT_ID, clientEmail=$TEST_CLIENT_EMAIL)", printed)
    }
}
