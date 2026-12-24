package org.yapyap.orchestrator.push

/**
 * What this device asks about a Firebase service-account key (docs/modules/mobile/push-notifications.md §2.1). The orchestrator
 * can't import the sender's transport layer, so the composition root implements this port. Nothing
 * returned or thrown quotes a key.
 */
internal interface PushGatewayKeys {
    /** Asks Google whether the key file [serviceAccountJson] may push for [projectId]. Nothing is pushed. */
    suspend fun checkFcmAccess(serviceAccountJson: String, projectId: String): FcmAccess
}

internal enum class FcmAccess {
    GRANTED,

    /** Not a service-account key file, so Google wasn't asked. */
    UNUSABLE_KEY,

    /** Google refused the key, or it lacks the right to send for that project. */
    DENIED,

    /** Google didn't answer, so nothing is known. */
    UNKNOWN,
}
