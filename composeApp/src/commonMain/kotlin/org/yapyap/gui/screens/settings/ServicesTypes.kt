package org.yapyap.gui.screens.settings

import org.yapyap.orchestrator.runtime.hosting.HostedIceServer
import org.yapyap.orchestrator.runtime.hosting.HostingRefusal
import org.yapyap.protocol.envelopes.FcmClientConfig

// The services pane's vocabulary (docs/modules/headless/plan.md §9, docs/modules/mobile/push-notifications.md §2).

/** What this device can host for its network. */
enum class HostedService { PushGateway, IceServer }

/** What a pasted or picked service-account key file is, as far as the form can tell before sending it. */
sealed interface ServiceAccountCheck {
    data object Empty : ServiceAccountCheck

    /** Not JSON, or not a service account's key: `type`, `project_id`, `client_email` or `private_key` is missing. */
    data object Malformed : ServiceAccountCheck

    data class Key(val projectId: String) : ServiceAccountCheck
}

/**
 * The Firebase setup form: the project's four public identifiers and its service account's key file, which
 * stays on this device.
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
    val refusal: HostingRefusal? = null,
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

/**
 * The STUN or TURN server form.
 *
 * @property addresses the `stun:`, `turn:` and `turns:` urls, separated by spaces or commas.
 * @property refusal why the core refused the last submit.
 */
data class IceServerForm(
    val addresses: String = "",
    val username: String = "",
    val credential: String = "",
    val refusal: HostingRefusal? = null,
) {
    /** The server as the core takes it, which checks the rest. */
    fun toServer(): HostedIceServer = HostedIceServer(
        urls = addresses.split(' ', ',', '\n').filter { it.isNotBlank() },
        username = username.trim().ifEmpty { null },
        credential = credential.trim().ifEmpty { null },
    )

    /** An address is given. */
    val complete: Boolean get() = toServer().urls.isNotEmpty()

    /** Leaves out the credential. */
    override fun toString(): String = "IceServerForm(addresses=$addresses)"
}

/** How a change the pane started ended, for it to tell the user. */
sealed interface ServicesNotice {
    /** The service was set up, or changed. */
    data class Saved(val service: HostedService) : ServicesNotice

    data class Removed(val service: HostedService) : ServicesNotice

    /** A removal was refused; a refused form shows it itself. */
    data class Refused(val reason: HostingRefusal) : ServicesNotice

    /** The call threw: an infrastructure failure, with its message or the fallback text. */
    data class Failed(val message: String) : ServicesNotice
}

/**
 * @property gatewayForm the Firebase setup dialog, open while not null.
 * @property iceServerForm the STUN or TURN server dialog, open while not null.
 * @property confirmingRemoval the service whose removal the user is asked to confirm.
 * @property busy a call is under way; the pane and the forms take no other until it ends.
 */
data class ServicesUiState(
    val gatewayForm: GatewayForm? = null,
    val iceServerForm: IceServerForm? = null,
    val confirmingRemoval: HostedService? = null,
    val busy: Boolean = false,
)
