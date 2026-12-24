package org.yapyap.testnet

import java.security.KeyPairGenerator
import java.util.*

/** A Firebase project as its owner sets it up, made up here: only the sandbox's push server takes its key. */
internal class FirebaseProject(val id: String) {
    /** The service account's key file. */
    val serviceAccount: String

    init {
        val key = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
        val pem = "-----BEGIN PRIVATE KEY-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray())
                    .encodeToString(key.encoded) + "\n-----END PRIVATE KEY-----\n"
        serviceAccount = """
            {"type": "service_account", "project_id": "$id", "client_email": "push@$id.iam.gserviceaccount.com",
             "token_uri": "https://oauth2.googleapis.com/token", "private_key": "${pem.replace("\n", "\\n")}"}
        """.trimIndent()
    }

    /** The `[pushGateway]` table of a relay's `services.toml`. */
    val services: String = """
        |[pushGateway]
        |projectId = "$id"
        |senderId = "1"
        |applicationId = "1:1:android:testnet"
        |apiKey = "testnet"
        |serviceAccount = '''
        |$serviceAccount
        |'''
        |""".trimMargin()
}
