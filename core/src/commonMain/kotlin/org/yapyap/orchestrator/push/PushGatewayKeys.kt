package org.yapyap.orchestrator.push

/**
 * What the setup asks about a Firebase service-account key (docs/mobile/push-notifications.md §2.1). The orchestrator
 * can't import the sender's transport layer, so the composition root implements this port. Nothing here touches the
 * keyring, and nothing returned or thrown quotes a key.
 */
internal interface PushGatewayKeys {
    /** Whether [serviceAccountJson] is a usable service-account key file. */
    suspend fun isServiceAccount(serviceAccountJson: String): Boolean

    /** Asks Google whether [serviceAccountJson], a usable key, may push for [projectId]. Nothing is pushed. */
    suspend fun checkFcmAccess(serviceAccountJson: String, projectId: String): FcmAccess
}

internal enum class FcmAccess {
    GRANTED,

    /** Google refused the key, or it lacks the right to send for that project. */
    DENIED,

    /** Google didn't answer, so nothing is known. */
    UNKNOWN,
}
