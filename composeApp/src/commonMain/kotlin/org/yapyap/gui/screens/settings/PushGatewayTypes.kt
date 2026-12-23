package org.yapyap.gui.screens.settings

import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.orchestrator.runtime.push.PushGatewayConfigRefusal
import org.yapyap.protocol.envelopes.FcmClientConfig

// The push gateway pane's vocabulary (docs/mobile/push-notifications.md §2).

/** What a pasted or picked service-account key file is, as far as the form can tell before sending it. */
sealed interface ServiceAccountCheck {
    data object Empty : ServiceAccountCheck

    /** Not JSON, or not a service account's key: `type`, `project_id`, `client_email` or `private_key` is missing. */
    data object Malformed : ServiceAccountCheck

    data class Key(val projectId: String) : ServiceAccountCheck
}

/**
 * The Firebase setup form: the project's four public identifiers and its service account's key file, which the
 * gateway keeps in this device's keyring.
 *
 * @property googleServicesUnreadable the `google-services.json` picked last held no Firebase Android app.
 * @property refusal why the core refused the last submit.
 */
data class GatewayForm(
    val projectId: String = "",
    val applicationId: String = "",
    val apiKey: String = "",
    val gcmSenderId: String = "",
    val serviceAccountJson: String = "",
    val googleServicesUnreadable: Boolean = false,
    val refusal: PushGatewayConfigRefusal? = null,
) {
    val keyCheck: ServiceAccountCheck get() = FirebaseFiles.checkServiceAccount(serviceAccountJson)

    /**
     * The project the key file belongs to, when it is another than the project named. Such a key works once the named
     * project's owner let its account push; saving asks Google whether it may.
     */
    val otherKeyProject: String?
        get() = (keyCheck as? ServiceAccountCheck.Key)?.projectId?.takeIf {
            projectId.isNotBlank() && it != projectId.trim()
        }

    /** The trimmed identifiers as the core config type, or null when one is blank or too long. */
    fun toConfig(): FcmClientConfig? = runCatching {
        FcmClientConfig(
            projectId = projectId.trim(),
            applicationId = applicationId.trim(),
            apiKey = apiKey.trim(),
            gcmSenderId = gcmSenderId.trim(),
        )
    }.getOrNull()

    /** All four identifiers are valid, with a key file. */
    val complete: Boolean
        get() = toConfig() != null && keyCheck is ServiceAccountCheck.Key

    /** The key file holds the service account's private key, so it is never printed. */
    override fun toString(): String = "GatewayForm(projectId=$projectId)"
}

/** How a gateway change the pane started ended, for it to tell the user. */
sealed interface GatewayNotice {
    /** The Firebase setup was saved: a new gateway, another project, or a new key of the same one. */
    data object Configured : GatewayNotice

    data object Disabled : GatewayNotice

    data class PublishRefused(val reason: GlobalEventRefusal) : GatewayNotice

    /** The call threw: an infrastructure failure, with its message or the fallback text. */
    data class Failed(val message: String) : GatewayNotice
}

/**
 * @property form the Firebase setup dialog, open while not null.
 * @property confirmingDisable the confirmation to turn the gateway off is shown.
 * @property busy a gateway call is under way; the pane and the form take no other until it ends.
 */
data class PushGatewayUiState(
    val form: GatewayForm? = null,
    val confirmingDisable: Boolean = false,
    val busy: Boolean = false,
)
