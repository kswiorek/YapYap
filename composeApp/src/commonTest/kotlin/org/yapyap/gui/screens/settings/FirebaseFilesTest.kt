package org.yapyap.gui.screens.settings

import org.yapyap.orchestrator.runtime.push.FcmGatewayPublicConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FirebaseFilesTest {
    @Test
    fun checkServiceAccount_keyFile_namesItsProject() {
        assertEquals(ServiceAccountCheck.Key("my-network-push"), FirebaseFiles.checkServiceAccount(serviceAccountJson()))
    }

    @Test
    fun checkServiceAccount_blank_isEmpty() {
        assertEquals(ServiceAccountCheck.Empty, FirebaseFiles.checkServiceAccount("  "))
    }

    @Test
    fun checkServiceAccount_notAKeyFile_isMalformed() {
        listOf(
            "not json",
            "[1, 2]",
            serviceAccountJson(type = "authorized_user"),
            serviceAccountJson().replace("\"private_key\"", "\"other_key\""),
            serviceAccountJson().replace("\"client_email\"", "\"other_email\""),
            serviceAccountJson(projectId = ""),
            googleServicesJson(),
        ).forEach { assertEquals(ServiceAccountCheck.Malformed, FirebaseFiles.checkServiceAccount(it), it) }
    }

    @Test
    fun googleServicesConfig_releaseAppAmongSeveral_takesItsIdentifiers() {
        val json = googleServicesJson(
            client("org.yapyap.debug", "1:1234567890:android:debug", "AIza-debug"),
            client("org.yapyap", "1:1234567890:android:release", "AIza-release"),
        )

        assertEquals(
            FcmGatewayPublicConfig("my-network-push", "1:1234567890:android:release", "AIza-release", "1234567890"),
            FirebaseFiles.googleServicesConfig(json),
        )
    }

    @Test
    fun googleServicesConfig_onlyAnotherApp_takesThatOne() {
        val json = googleServicesJson(client("org.yapyap.debug", "1:1234567890:android:debug", "AIza-debug"))

        assertEquals("1:1234567890:android:debug", FirebaseFiles.googleServicesConfig(json)?.applicationId)
    }

    @Test
    fun googleServicesConfig_notOne_isNull() {
        listOf(
            "not json",
            serviceAccountJson(),
            googleServicesJson(*emptyArray<String>()),
            googleServicesJson(client("org.yapyap", "1:1234567890:android:release", apiKey = null)),
        ).forEach { assertNull(FirebaseFiles.googleServicesConfig(it), it) }
    }

    private fun client(packageName: String, appId: String, apiKey: String?): String {
        val keys = apiKey?.let { """[{"current_key": "$it"}]""" } ?: "[]"
        return """{"client_info": {"mobilesdk_app_id": "$appId", "android_client_info": {"package_name": "$packageName"}},
            "oauth_client": [], "api_key": $keys}"""
    }

    private fun googleServicesJson(
        vararg clients: String = arrayOf(client("org.yapyap", "1:1234567890:android:release", "AIza-release")),
    ): String = """{"project_info": {"project_number": "1234567890", "project_id": "my-network-push",
        "storage_bucket": "my-network-push.firebasestorage.app"}, "client": [${clients.joinToString(",")}],
        "configuration_version": "1"}"""
}

/** A service account's key file as Google issues it, with a placeholder where the private key goes. */
fun serviceAccountJson(projectId: String = "my-network-push", type: String = "service_account"): String = """
    {
      "type": "$type",
      "project_id": "$projectId",
      "private_key_id": "0123456789abcdef",
      "private_key": "-----BEGIN PRIVATE KEY-----\nMIIEvQ\n-----END PRIVATE KEY-----\n",
      "client_email": "firebase-adminsdk@$projectId.iam.gserviceaccount.com",
      "token_uri": "https://oauth2.googleapis.com/token"
    }
""".trimIndent()
