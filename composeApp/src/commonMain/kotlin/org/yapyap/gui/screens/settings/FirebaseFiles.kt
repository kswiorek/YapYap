package org.yapyap.gui.screens.settings

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.yapyap.gui.session.runGuarded
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * What the push gateway's setup reads from the two files the Firebase console hands out
 * (docs/mobile/push-notifications.md, P5's headless setup): the app's `google-services.json`, which holds the four
 * public identifiers, and the service account's key file. Only enough is read to fill the form and check it before
 * it is sent; the core checks the key file itself again, and decodes its private key.
 */
object FirebaseFiles {
    /**
     * The Android app phones register under: the release build's package in `androidApp/build.gradle.kts`
     * (`FirebaseFilesBuildTest` keeps the two equal).
     */
    const val ANDROID_PACKAGE = "org.yapyap"

    /**
     * The largest file the setup reads. Google's key files are about 2.4 KB and a `google-services.json` a few; this
     * only keeps a large file picked by mistake from being read whole.
     */
    const val MAX_FILE_BYTES = 64L * 1024

    /**
     * The four identifiers of [json], a `google-services.json`: those of its app for [ANDROID_PACKAGE], or of its
     * first app when it has none for it. Null when it isn't one.
     */
    fun googleServicesConfig(json: String): FcmClientConfig? {
        val root = parseObject(json) ?: return null
        val project = root["project_info"] as? JsonObject ?: return null
        val clients = (root["client"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val client = clients.firstOrNull { it.packageName() == ANDROID_PACKAGE } ?: clients.firstOrNull() ?: return null
        val apiKey = (client["api_key"] as? JsonArray).orEmpty()
            .firstNotNullOfOrNull { (it as? JsonObject)?.text("current_key") }
        return runCatching {
            FcmClientConfig(
                projectId = project.text("project_id") ?: return null,
                applicationId = (client["client_info"] as? JsonObject)?.text("mobilesdk_app_id") ?: return null,
                apiKey = apiKey ?: return null,
                gcmSenderId = project.text("project_number") ?: return null,
            )
        }.getOrNull()
    }

    /** What [json] is as a service account's key file. It never quotes the file, which holds the private key. */
    fun checkServiceAccount(json: String): ServiceAccountCheck {
        if (json.isBlank()) return ServiceAccountCheck.Empty
        val root = parseObject(json) ?: return ServiceAccountCheck.Malformed
        val projectId = root.text("project_id")
        val complete = root.text("type") == "service_account" && projectId != null &&
            root.text("client_email") != null && root.text("private_key") != null
        return if (complete) ServiceAccountCheck.Key(checkNotNull(projectId)) else ServiceAccountCheck.Malformed
    }

    private fun parseObject(json: String): JsonObject? =
        runGuarded { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject

    private fun JsonObject.packageName(): String? =
        ((get("client_info") as? JsonObject)?.get("android_client_info") as? JsonObject)?.text("package_name")

    private fun JsonObject.text(field: String): String? =
        (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}
